package io.github.stream29.kodex.agentsession

import io.github.stream29.kodex.agentsession.contract.AgentCatalogPage
import io.github.stream29.kodex.agentsession.contract.AgentCatalogQuery
import io.github.stream29.kodex.agentsession.contract.AgentForkRejected
import io.github.stream29.kodex.agentsession.contract.RunningSubagentsPreventDeletion
import io.github.stream29.kodex.agentsession.contract.SchedulesPreventArchiving
import io.github.stream29.kodex.agentsession.contract.SessionApplicationService
import io.github.stream29.kodex.agentsession.contract.SessionCatalogSummary
import io.github.stream29.kodex.agentsession.contract.SessionTitleGenerationResult
import io.github.stream29.kodex.agentsession.contract.SessionTitleGenerator
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SubagentCreationMode
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogEntry
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.eventbus.contract.DynamicEventId
import io.github.stream29.kodex.eventbus.contract.encode
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.rpc.models.SessionArchiveReceipt
import io.github.stream29.kodex.rpc.models.SessionSpawnRejection
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.SubagentSpawnRejection
import io.github.stream29.kodex.rpc.models.SubagentSpawnRequest
import io.github.stream29.kodex.rpc.models.SubagentSpawnResult
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.SessionHasRunningSubagents
import io.github.stream29.kodex.utils.rpcexception.SessionHasSchedules
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Optional dependencies enabling automatic default session title generation on first submit. */
public class SessionTitleGenerationConfig(
    public val backgroundScope: CoroutineScope,
    public val readControls: suspend (AgentId) -> ControlsSnapshot,
    public val settings: () -> SessionTitleSettings,
    public val generator: SessionTitleGenerator,
)

/** Snapshot captured before interactive submit so title generation launches only on first admission. */
public data class PreparedSessionTitle(
    public val agentId: AgentId,
    public val epoch: RevertClock,
    public val userText: String,
    public val settings: SessionTitleSettings,
)

/** Concrete session lifecycle, creation, subagent spawning, rename, fork, and title-generation service. */
public class SessionOperations(
    private val repository: SessionApplicationService,
    private val invocations: InvocationVerifierPort,
    private val creation: AgentCreationResolver = AgentCreationResolver(),
    private val modelsForProvider: (String?) -> List<ModelInfo> = { emptyList() },
    private val catalogChanges: Flow<Long> = emptyFlow(),
    private val checkAdmission: () -> Unit = {},
    private val onTreeDeleting: OnTreeDeleting = OnTreeDeleting {},
    private val titleGeneration: SessionTitleGenerationConfig? = null,
) {
    private val inFlightTitles = mutableSetOf<Pair<AgentId, RevertClock>>()

    public fun observeSessionCatalog(): Flow<Long> = flow {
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

    public suspend fun listSessionSummaries(includeArchived: Boolean): List<SessionCatalogSummary> {
        checkAdmission()
        return repository.listSessionSummaries(includeArchived)
    }

    public suspend fun listAgents(query: AgentCatalogQuery): AgentCatalogPage {
        checkAdmission()
        return repository.listAgents(query)
    }

    public suspend fun spawnSession(request: SessionSpawnRequest): SessionSpawnResult {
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

    public suspend fun spawnSubagent(request: SubagentSpawnRequest): SubagentSpawnResult {
        checkAdmission()
        val parentId = request.source.agentId
        val invocation = request.source.invocationId
        fun reject(reason: SubagentSpawnRejection): SubagentSpawnResult = SubagentSpawnResult.Rejected(reason)
        if (!invocations.isLive(parentId, invocation)) return reject(SubagentSpawnRejection.InvalidSource)
        if (request.message.isBlank()) return reject(SubagentSpawnRejection.InvalidMessage)
        if (request.name.isBlank() || request.name.any { it.isISOControl() }) {
            return reject(SubagentSpawnRejection.InvalidConfiguration)
        }
        val parent = readCreationSource(repository, parentId) ?: return reject(SubagentSpawnRejection.InvalidSource)
        if (parent.subagentCreationMode == SubagentCreationMode.Reject) {
            return reject(SubagentSpawnRejection.CreationRejected)
        }
        val settings = when (val decision = creation.resolve(
            parent, request.cwd, request.providerConfig, modelsForProvider,
        )) {
            is AgentCreation.Ready -> decision.settings
            is AgentCreation.Rejected -> return reject(decision.reason.toSubagentRejection())
        }
        if (!invocations.isLive(parentId, invocation)) return reject(SubagentSpawnRejection.InvalidSource)
        val current = readCreationSource(repository, parentId) ?: return reject(SubagentSpawnRejection.InvalidSource)
        if (current.subagentCreationMode == SubagentCreationMode.Reject) {
            return reject(SubagentSpawnRejection.CreationRejected)
        }
        if (current.cwd != parent.cwd) return reject(SubagentSpawnRejection.InvalidDirectory)
        if (current.creationFacts() != parent.creationFacts()) return reject(SubagentSpawnRejection.InvalidConfiguration)
        checkAdmission()
        // The repository writes the child, parent anchor and first-input obligation in one transaction.
        val child = repository.spawnSubagent(
            parentId,
            settings.copy(name = request.name.trim(), instructions = "").withFreshHistoryIdentity(),
            StableUserMessage(listOf(ContentItem.InputText(request.message))),
        )
        return SubagentSpawnResult.Created(
            rootAgentId = child.rootAgentId,
            parentAgentId = parentId,
            agentId = child.agentId,
            completionEventId = DynamicEventId.Completed(child.agentId).encode(),
        )
    }

    public suspend fun isRootAgent(agentId: AgentId): Boolean {
        checkAdmission()
        return repository.getAgentRecord(agentId)?.let { it.parentAgentId == null } == true
    }

    public suspend fun getSessionName(agentId: AgentId): String? {
        checkAdmission()
        val record = repository.getAgentRecord(agentId) ?: throw AgentNotFound()
        if (record.parentAgentId != null) throw SessionNotFound()
        return repository.getSessionName(agentId)
    }

    public suspend fun renameAgent(agentId: AgentId, name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty() || name.any(Char::isISOControl)) {
            throw AgentOperationRejected(BusinessErrorCode.INVALID_REQUEST, "Agent name must be non-blank single-line text.")
        }
        checkAdmission()
        repository.getAgentRecord(agentId) ?: throw AgentNotFound()
        repository.renameAgent(agentId, trimmed)
    }

    public suspend fun renameSession(agentId: AgentId, name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) {
            throw AgentOperationRejected(BusinessErrorCode.INVALID_REQUEST, "Session name must not be blank.")
        }
        checkAdmission()
        val record = repository.getAgentRecord(agentId) ?: throw AgentNotFound()
        if (record.parentAgentId != null) throw SessionNotFound()
        repository.renameSession(agentId, trimmed)
    }

    public suspend fun deleteSession(rootAgentId: AgentId): Boolean {
        checkAdmission()
        val record = repository.getAgentRecord(rootAgentId) ?: return false
        if (record.parentAgentId != null) throw SessionNotFound()
        onTreeDeleting.onDeleting(rootAgentId)
        try {
            repository.delete(rootAgentId)
        } catch (_: RunningSubagentsPreventDeletion) {
            throw SessionHasRunningSubagents()
        }
        return true
    }

    public suspend fun archiveSession(rootAgentId: AgentId): SessionArchiveReceipt {
        checkAdmission()
        val result = try {
            repository.archiveSession(rootAgentId) ?: throw SessionNotFound()
        } catch (_: SchedulesPreventArchiving) {
            throw SessionHasSchedules()
        }
        return SessionArchiveReceipt(rootAgentId = rootAgentId, lifecycle = result.lifecycle, changed = result.changed)
    }

    public suspend fun unarchiveSession(rootAgentId: AgentId): SessionArchiveReceipt {
        checkAdmission()
        val result = repository.unarchiveSession(rootAgentId) ?: throw SessionNotFound()
        return SessionArchiveReceipt(rootAgentId = rootAgentId, lifecycle = result.lifecycle, changed = result.changed)
    }

    public suspend fun forkAgent(agentId: AgentId): AgentId = fork(agentId, null, null)

    public suspend fun forkAgentHistory(agentId: AgentId, untilExclusive: Long, expectedCacheNonce: Long): AgentId =
        fork(agentId, untilExclusive, RevertClock(expectedCacheNonce))

    public suspend fun <T> withPersistedAgent(agentId: AgentId, action: suspend (StoredAgent) -> T): T {
        checkAdmission()
        return action(repository.getAgentRecord(agentId) ?: throw AgentNotFound())
    }

    /** Runs before submit; a rejected submit must leave no in-flight reservation. */
    public suspend fun prepareSubmitTitle(
        agentId: AgentId,
        targetEpoch: RevertClock?,
        content: List<ContentItem>,
    ): PreparedSessionTitle? {
        val config = titleGeneration ?: return null
        return try {
            readTitleCandidate(config, agentId, targetEpoch, content)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            null // Title eligibility must not prevent an otherwise valid submit.
        }
    }

    public fun launchPreparedTitle(prepared: PreparedSessionTitle?) {
        val config = titleGeneration ?: return
        if (prepared == null) return
        val key = prepared.agentId to prepared.epoch
        if (!synchronized(inFlightTitles) { inFlightTitles.add(key) }) return
        config.backgroundScope.launch {
            try {
                val result = config.generator.generateTitle(
                    userText = prepared.userText,
                    model = prepared.settings.model,
                    reasoningEffort = prepared.settings.reasoningEffort,
                )
                if (result is SessionTitleGenerationResult.Generated) {
                    repository.compareAndSetDefaultSessionName(prepared.agentId, result.title)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // An optional title request must never fail the session or turn.
            }
        }.invokeOnCompletion {
            // Also release if the owner was cancelled before the coroutine started.
            synchronized(inFlightTitles) { inFlightTitles.remove(key) }
        }
    }

    private suspend fun readTitleCandidate(
        config: SessionTitleGenerationConfig,
        agentId: AgentId,
        targetEpoch: RevertClock?,
        content: List<ContentItem>,
    ): PreparedSessionTitle? {
        val currentSettings = config.settings()
        if (currentSettings.providerId == null) return null
        val text = content.firstNonblankInputText() ?: return null
        if (!isRootAgent(agentId) || repository.getSessionName(agentId) != null) return null
        val storage = repository.getAgentStorage(agentId) ?: return null
        val head = storage.currentHead()
        if (targetEpoch != null && targetEpoch != head.revertClock) return null
        val key = agentId to head.revertClock
        if (synchronized(inFlightTitles) { key in inFlightTitles }) return null

        // Read pending messages before taking the history bound, so messages
        // moving from the queue into history are considered on either side.
        val hasPendingText = config.readControls(agentId).commands
            .filterIsInstance<TurnControl.Steer>()
            .any { control ->
                control.events.any { (it as? StableUserMessage)?.content?.firstNonblankInputText() != null }
            }
        if (hasPendingText) return null
        val historyHead = storage.currentHead()
        if (historyHead.revertClock != head.revertClock) return null
        if (historyHead.headIndex > 0L && storage
                .getCommitsIn(1L..historyHead.headIndex, setOf(CommitType.IndexEventSteer))
                .any { (it.commit as? StableUserMessage)?.content?.firstNonblankInputText() != null }
        ) return null
        return PreparedSessionTitle(agentId, head.revertClock, text, currentSettings)
    }

    private suspend fun fork(agentId: AgentId, boundary: Long?, epoch: RevertClock?): AgentId {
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
}

private fun SessionSpawnRejection.toSubagentRejection(): SubagentSpawnRejection = when (this) {
    SessionSpawnRejection.InvalidSource -> SubagentSpawnRejection.InvalidSource
    SessionSpawnRejection.InvalidConfiguration -> SubagentSpawnRejection.InvalidConfiguration
    SessionSpawnRejection.ProviderUnavailable -> SubagentSpawnRejection.ProviderUnavailable
    SessionSpawnRejection.UnknownEnvironment -> SubagentSpawnRejection.UnknownEnvironment
    SessionSpawnRejection.EnvironmentOffline -> SubagentSpawnRejection.EnvironmentOffline
    SessionSpawnRejection.EnvironmentRevoked -> SubagentSpawnRejection.EnvironmentRevoked
    SessionSpawnRejection.EnvironmentRequired, SessionSpawnRejection.InvalidDirectory ->
        SubagentSpawnRejection.InvalidDirectory
}

private fun List<ContentItem>.firstNonblankInputText(): String? =
    firstNotNullOfOrNull { (it as? ContentItem.InputText)?.text?.takeIf(String::isNotBlank) }
