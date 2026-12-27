package io.github.stream29.kodex.agentsession

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentsession.contract.AgentCatalogPage
import io.github.stream29.kodex.agentsession.contract.AgentCatalogQuery
import io.github.stream29.kodex.agentsession.contract.AgentForkRejected
import io.github.stream29.kodex.agentsession.contract.normalizeSingleLineAgentName
import io.github.stream29.kodex.agentsession.contract.RunningSubagentsPreventDeletion
import io.github.stream29.kodex.agentsession.contract.SchedulesPreventArchiving
import io.github.stream29.kodex.agentsession.contract.PreparedSessionTitleTarget
import io.github.stream29.kodex.agentsession.contract.SessionApplicationService
import io.github.stream29.kodex.agentsession.contract.SessionCatalogSummary
import io.github.stream29.kodex.agentsession.contract.SessionTitleGenerationResult
import io.github.stream29.kodex.agentsession.contract.SessionTitleGenerator
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SubagentCreationMode
import io.github.stream29.kodex.agentstorage.contract.AgentAccessReviewer
import io.github.stream29.kodex.agentstorage.contract.AgentDerivationSource
import io.github.stream29.kodex.agentstorage.contract.AgentWriteDenied
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.ext.withFreshHistoryIdentity
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogEntry
import io.github.stream29.kodex.backend.http.boundDiagnostic
import io.github.stream29.kodex.backend.http.protectDiagnosticCredentials
import io.github.stream29.kodex.backend.http.singleLineDiagnostic
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.eventbus.contract.DynamicEventId
import io.github.stream29.kodex.eventbus.contract.encode
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.identity.userContextElement
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiFailureDiagnostic
import io.github.stream29.kodex.openai.OpenAiFailureDiagnosticCarrier
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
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
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private val sessionTitleLogger = KotlinLogging.logger {}
private val SessionTitleEligibilityTimeout: Duration = 2.seconds
private val SessionTitleGenerationTimeout: Duration = 30.seconds
private const val MaxOpenAiDiagnosticCauseDepth: Int = 16

/** Optional dependencies enabling automatic default session title generation on first submit. */
public class SessionTitleGenerationConfig(
    public val backgroundScope: CoroutineScope,
    public val readControls: suspend (AgentId) -> ControlsSnapshot,
    public val settings: suspend () -> SessionTitleSettings,
    public val generator: SessionTitleGenerator,
    public val resolveTarget: (suspend () -> PreparedSessionTitleTarget?)? = null,
    public val sanitizeFailure: (Throwable) -> Throwable = { it },
)

/** Snapshot captured before interactive submit so title generation launches only on first admission. */
internal sealed class PreparedSessionTitle(
    val agentId: AgentId,
    val epoch: RevertClock,
    val userText: String,
) {
    class Resolved(
        agentId: AgentId, epoch: RevertClock, userText: String,
        val target: PreparedSessionTitleTarget,
    ) : PreparedSessionTitle(agentId, epoch, userText) {
        init {
            require(target.providerId.isNotBlank()) { "Session title providerId must be null or non-blank." }
        }
    }

    class SettingsOnly(
        agentId: AgentId, epoch: RevertClock, userText: String,
        val settings: SessionTitleSettings,
    ) : PreparedSessionTitle(agentId, epoch, userText)
}

/** Concrete session lifecycle, creation, subagent spawning, rename, fork, and title-generation service. */
public class SessionOperations(
    private val repository: SessionApplicationService,
    private val invocations: InvocationVerifierPort,
    private val creation: AgentCreationResolver = AgentCreationResolver(),
    private val catalogChanges: Flow<Long> = emptyFlow(),
    private val checkAdmission: () -> Unit = {},
    private val titleGeneration: SessionTitleGenerationConfig? = null,
    reviewer: AgentAccessReviewer,
) {
    private val access = AgentAccess(repository, checkAdmission, reviewer)
    private val inFlightTitles = mutableMapOf<Pair<AgentId, RevertClock>, Job>()

    public fun observeSessionCatalog(): Flow<Long> = flow {
        access.caller()
        emitAll(catalogChanges)
    }

    public suspend fun getSessionCatalog(includeArchived: Boolean): List<SessionCatalogEntry> {
        access.caller()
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
        access.caller()
        return repository.listSessionSummaries(includeArchived)
    }

    public suspend fun listAgents(query: AgentCatalogQuery): AgentCatalogPage {
        val parent = query.parentAgentId
        if (parent == null) access.caller()
        else if (access.review(parent, AgentAction.ListAgents) == null) return AgentCatalogPage(emptyList(), hasMore = false)
        return repository.listAgents(query)
    }

    public suspend fun readCreationFacts(agentId: AgentId): CreationFacts? {
        access.review(agentId, AgentAction.Derive) ?: return null
        return readCreationSource(repository, agentId)?.creationFacts()
    }

    public suspend fun spawnSession(
        request: SessionSpawnRequest,
        conditions: CreationConditions? = null,
    ): SessionSpawnResult {
        access.caller()
        val name = request.name?.let {
            normalizeSingleLineAgentName(it)
                ?: return SessionSpawnResult.Rejected(SessionSpawnRejection.InvalidConfiguration)
        }
        val invalidSource = SessionSpawnResult.Rejected(SessionSpawnRejection.InvalidSource)
        val inherited = request.source?.let {
            access.review(it.agentId, AgentAction.Derive) ?: return invalidSource
            if (!invocations.isLive(it.agentId, it.invocationId)) return invalidSource
            readCreationSource(repository, it.agentId) ?: return invalidSource
        }
        val resolved = when (val decision = creation.resolve(
            inherited, request.cwd, request.providerConfig, conditions, isRoot = true,
        )) {
            is AgentCreation.Ready -> decision
            is AgentCreation.Rejected -> return SessionSpawnResult.Rejected(decision.reason)
        }
        val settings = resolved.settings
        request.source?.let {
            if (access.review(it.agentId, AgentAction.Derive) == null ||
                !invocations.isLive(it.agentId, it.invocationId) ||
                readCreationSource(repository, it.agentId)?.creationFacts() != inherited?.creationFacts()
            ) return invalidSource
        }
        creation.allocationRejection(resolved)?.let { return SessionSpawnResult.Rejected(it) }
        checkAdmission()
        recheckAgentCaller()
        val allocation = request.source?.let { NonCancellable + AgentDerivationSource(it.agentId) } ?: NonCancellable
        return withContext(allocation) {
            val root = try {
                repository.create(settings.cwd, settings.runner.providerConfig, name)
            } catch (_: AgentWriteDenied) {
                return@withContext invalidSource
            }
            try {
                val storage = repository.getAgentStorage(root) as MutableKodexAgentStorage
                val initialRevertClock = storage.initialize(settings.copy(name = ""))
                // The wire retains this historical field. A newly created root has no live invocation.
                SessionSpawnResult.Created(root, invocationId = "", initialRevertClock = initialRevertClock)
            } catch (failure: Throwable) {
                // Allocation has committed. A failed or denied cleanup is not proof of non-application.
                runCatching { repository.delete(root) }.onFailure(failure::addSuppressed)
                throw failure
            }
        }
    }

    public suspend fun spawnSubagent(
        request: SubagentSpawnRequest,
        conditions: CreationConditions? = null,
    ): SubagentSpawnResult {
        val decision = access.review(request.source.agentId, AgentAction.Derive)
            ?: return SubagentSpawnResult.Rejected(SubagentSpawnRejection.InvalidSource)
        return decision.asOwner { spawnChild(request, conditions) }
    }

    private suspend fun spawnChild(
        request: SubagentSpawnRequest,
        conditions: CreationConditions?,
    ): SubagentSpawnResult {
        val parentId = request.source.agentId
        val invocation = request.source.invocationId
        fun reject(reason: SubagentSpawnRejection): SubagentSpawnResult = SubagentSpawnResult.Rejected(reason)
        if (!invocations.isLive(parentId, invocation)) return reject(SubagentSpawnRejection.InvalidSource)
        if (request.message.isBlank()) return reject(SubagentSpawnRejection.InvalidMessage)
        val name = normalizeSingleLineAgentName(request.name)
            ?: return reject(SubagentSpawnRejection.InvalidConfiguration)
        val parent = readCreationSource(repository, parentId) ?: return reject(SubagentSpawnRejection.InvalidSource)
        if (parent.subagentCreationMode == SubagentCreationMode.Reject) {
            return reject(SubagentSpawnRejection.CreationRejected)
        }
        val decision = when (val resolved = creation.resolve(
            parent, request.cwd, request.providerConfig, conditions,
        )) {
            is AgentCreation.Ready -> resolved
            is AgentCreation.Rejected -> return reject(resolved.reason.toSubagentRejection())
        }
        val settings = decision.settings
        if (access.review(parentId, AgentAction.Derive) == null) return reject(SubagentSpawnRejection.InvalidSource)
        if (!invocations.isLive(parentId, invocation)) return reject(SubagentSpawnRejection.InvalidSource)
        val current = readCreationSource(repository, parentId) ?: return reject(SubagentSpawnRejection.InvalidSource)
        if (current.subagentCreationMode == SubagentCreationMode.Reject) {
            return reject(SubagentSpawnRejection.CreationRejected)
        }
        if (current.cwd != parent.cwd) return reject(SubagentSpawnRejection.InvalidDirectory)
        if (current.creationFacts() != parent.creationFacts()) return reject(SubagentSpawnRejection.InvalidConfiguration)
        creation.allocationRejection(decision)?.let { return reject(it.toSubagentRejection()) }
        checkAdmission()
        recheckAgentCaller()
        // The repository writes the child, parent anchor and first-input obligation in one transaction,
        // or inserts nothing and reports null when the parent source is missing under the tree lock.
        val child = repository.spawnSubagent(
            parentId,
            settings.copy(name = name, instructions = "").withFreshHistoryIdentity(),
            StableUserMessage(listOf(ContentItem.InputText(request.message))),
        ) ?: return reject(SubagentSpawnRejection.InvalidSource)
        return SubagentSpawnResult.Created(
            rootAgentId = child.rootAgentId,
            parentAgentId = parentId,
            agentId = child.agentId,
            completionEventId = DynamicEventId.Completed(child.agentId).encode(),
        )
    }

    public suspend fun isRootAgent(agentId: AgentId): Boolean {
        access.review(agentId, AgentAction.History) ?: return false
        return repository.getAgentRecord(agentId)?.let { it.parentAgentId == null } == true
    }

    public suspend fun getSessionName(agentId: AgentId): String? {
        val record = access.record(agentId, AgentAction.History)
        if (record.parentAgentId != null) throw SessionNotFound()
        return repository.getSessionName(agentId)
    }

    public suspend fun renameAgent(agentId: AgentId, name: String): String {
        val canonical = normalizeSingleLineAgentName(name)
            ?: throw AgentOperationRejected(SessionRejectionReason.INVALID_REQUEST, "Agent name must be non-blank single-line text.")
        access.asOwner(agentId, AgentAction.Configure) {
            val record = repository.getAgentRecord(agentId) ?: throw AgentNotFound()
            repository.renameAgent(agentId, canonical)
            if (record.parentAgentId == null) cancelInFlightTitles(agentId)
        }
        return canonical
    }

    public suspend fun renameSession(agentId: AgentId, name: String): String {
        val canonical = normalizeSingleLineAgentName(name)
            ?: throw AgentOperationRejected(SessionRejectionReason.INVALID_REQUEST, "Session name must be non-blank single-line text.")
        access.asOwner(agentId, AgentAction.Configure) {
            val record = repository.getAgentRecord(agentId) ?: throw AgentNotFound()
            if (record.parentAgentId != null) throw SessionNotFound()
            repository.renameSession(agentId, canonical)
            cancelInFlightTitles(agentId)
        }
        return canonical
    }

    /**
     * Returns `false` for an absent target and `true` after committed deletion and title cancellation.
     * Once repository deletion starts, cancellation or failure does not imply rollback.
     *
     * @throws SessionNotFound if the target exists but is not a root.
     * @throws SessionHasRunningSubagents if a descendant has an active lease.
     */
    public suspend fun deleteSession(rootAgentId: AgentId): Boolean {
        val decision = access.review(rootAgentId, AgentAction.Control) ?: return false
        currentCoroutineContext().ensureActive()
        val deleted = try {
            decision.asOwner { repository.delete(rootAgentId) }
        } catch (_: RunningSubagentsPreventDeletion) {
            throw SessionHasRunningSubagents()
        }
        if (deleted) cancelInFlightTitles(rootAgentId)
        return deleted
    }

    public suspend fun archiveSession(rootAgentId: AgentId): SessionArchiveReceipt {
        val decision = access.review(rootAgentId, AgentAction.Control) ?: throw SessionNotFound()
        val result = try {
            decision.asOwner { repository.archiveSession(rootAgentId) } ?: throw SessionNotFound()
        } catch (_: SchedulesPreventArchiving) {
            throw SessionHasSchedules()
        }
        return SessionArchiveReceipt(rootAgentId = rootAgentId, lifecycle = result.lifecycle, changed = result.changed)
    }

    public suspend fun unarchiveSession(rootAgentId: AgentId): SessionArchiveReceipt {
        val decision = access.review(rootAgentId, AgentAction.Control) ?: throw SessionNotFound()
        val result = decision.asOwner { repository.unarchiveSession(rootAgentId) }
            ?: throw SessionNotFound()
        return SessionArchiveReceipt(rootAgentId = rootAgentId, lifecycle = result.lifecycle, changed = result.changed)
    }

    public suspend fun forkAgent(agentId: AgentId): AgentId = fork(agentId, null, null)

    public suspend fun forkAgentHistory(agentId: AgentId, untilExclusive: Long, expectedCacheNonce: Long): AgentId =
        fork(agentId, untilExclusive, RevertClock(expectedCacheNonce))

    public suspend fun <T> withPersistedAgent(agentId: AgentId, action: AgentAction, block: suspend (StoredAgent) -> T): T {
        return block(access.record(agentId, action))
    }

    /** Runs under the target owner before submit; a rejected submit leaves no reservation. */
    internal suspend fun prepareSubmitTitle(
        agentId: AgentId,
        targetEpoch: RevertClock?,
        content: List<ContentItem>,
    ): PreparedSessionTitle? {
        val config = titleGeneration ?: return null
        val text = content.firstNonblankInputText() ?: return null
        var currentSettings: SessionTitleSettings? = null
        var observedEpoch = targetEpoch
        return try {
            when (val probe = withTimeoutOrNull(SessionTitleEligibilityTimeout) {
                val settings = config.settings()
                if (settings.providerId == null) return@withTimeoutOrNull EligibilityProbeResult.NotEligible
                currentSettings = settings
                readTitleCandidate(config, settings, agentId, targetEpoch, text) { observedEpoch = it }
            }) {
                null -> {
                    logTitleTimeout(
                        context = titleLogContext("eligibility", agentId, observedEpoch, currentSettings),
                        timeout = SessionTitleEligibilityTimeout,
                    )
                    null
                }
                EligibilityProbeResult.NotEligible -> null
                is EligibilityProbeResult.Ready -> probe.prepared
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            logTitleFailure(
                context = titleLogContext("eligibility", agentId, observedEpoch, currentSettings),
                failure = failure,
                sanitizeFailure = config.sanitizeFailure,
            )
            null // Title eligibility must not prevent an otherwise valid submit.
        }
    }

    internal fun launchPreparedTitle(prepared: PreparedSessionTitle?) {
        val config = titleGeneration ?: return
        if (prepared == null) return
        val key = prepared.agentId to prepared.epoch
        val job = synchronized(inFlightTitles) {
            if (key in inFlightTitles) return
            val created = config.backgroundScope.launch(userContextElement(currentUser()), start = CoroutineStart.LAZY) {
                runPreparedTitle(config, prepared)
            }
            inFlightTitles[key] = created
            created.invokeOnCompletion {
                synchronized(inFlightTitles) {
                    if (inFlightTitles[key] === created) {
                        inFlightTitles.remove(key)
                    }
                }
            }
            created
        }
        try {
            job.start()
        } catch (failure: Throwable) {
            job.cancel()
            throw failure
        }
    }

    private fun cancelInFlightTitles(rootAgentId: AgentId) {
        val jobs = synchronized(inFlightTitles) {
            inFlightTitles.entries.mapNotNull { (key, job) -> if (key.first == rootAgentId) job else null }
        }
        jobs.forEach(Job::cancel)
    }

    private suspend fun runPreparedTitle(
        config: SessionTitleGenerationConfig,
        prepared: PreparedSessionTitle,
    ) {
        var stage = "precheck"
        val stepResult = try {
            withTimeoutOrNull(SessionTitleGenerationTimeout) {
                if (access.review(prepared.agentId, AgentAction.Personal) == null) {
                    return@withTimeoutOrNull TitleGenerationStepResult.Skipped
                }
                val liveSettings = config.settings()
                if (liveSettings.providerId == null) return@withTimeoutOrNull TitleGenerationStepResult.Skipped
                if (prepared is PreparedSessionTitle.Resolved && liveSettings.providerId != prepared.target.providerId) {
                    return@withTimeoutOrNull TitleGenerationStepResult.Skipped
                }
                if (repository.readUnnamedRootRevertClock(prepared.agentId) != prepared.epoch) {
                    return@withTimeoutOrNull TitleGenerationStepResult.Skipped
                }
                stage = "generate"
                val result = when (prepared) {
                    is PreparedSessionTitle.Resolved -> config.generator.generateTitle(
                        prepared.userText, prepared.target.model, prepared.target.reasoningEffort,
                        expectedTarget = prepared.target,
                    )
                    is PreparedSessionTitle.SettingsOnly -> config.generator.generateTitle(
                        prepared.userText, prepared.settings.model, prepared.settings.reasoningEffort,
                        expectedTarget = null,
                    )
                }
                TitleGenerationStepResult.Completed(result)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            logTitleFailure(
                context = prepared.logContext(stage),
                failure = failure,
                sanitizeFailure = config.sanitizeFailure,
            )
            return
        }

        if (stepResult == null) {
            logTitleTimeout(
                context = prepared.logContext(stage),
                timeout = SessionTitleGenerationTimeout,
            )
            return
        }

        val generated = when (stepResult) {
            TitleGenerationStepResult.Skipped -> return
            is TitleGenerationStepResult.Completed -> when (val result = stepResult.result) {
                is SessionTitleGenerationResult.Generated -> result
                is SessionTitleGenerationResult.Rejected -> {
                    val stillEnabled = try {
                        config.settings().providerId != null
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        currentCoroutineContext().ensureActive()
                        true
                    }
                    if (stillEnabled) {
                        logTitleRejected(prepared.logContext("generate"), result.reason)
                    }
                    return
                }
            }
        }

        currentCoroutineContext().ensureActive()
        try {
            repository.compareAndSetDefaultSessionName(prepared.agentId, generated.title, prepared.epoch)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            logTitleFailure(
                context = prepared.logContext("persist"),
                failure = failure,
                sanitizeFailure = config.sanitizeFailure,
            )
        }
    }

    private suspend fun readTitleCandidate(
        config: SessionTitleGenerationConfig,
        currentSettings: SessionTitleSettings,
        agentId: AgentId,
        targetEpoch: RevertClock?,
        text: String,
        onEpochObserved: (RevertClock) -> Unit,
    ): EligibilityProbeResult {
        checkAdmission()
        val epoch = repository.readUnnamedRootRevertClock(agentId) ?: return EligibilityProbeResult.NotEligible
        onEpochObserved(epoch)
        if (targetEpoch != null && targetEpoch != epoch) return EligibilityProbeResult.NotEligible
        val key = agentId to epoch
        if (synchronized(inFlightTitles) { key in inFlightTitles }) return EligibilityProbeResult.NotEligible

        // Read pending messages before checking history so messages moving from
        // the queue into history are observed on at least one side.
        val hasPendingText = config.readControls(agentId).commands
            .filterIsInstance<TurnControl.Steer>()
            .any { control ->
                control.events.any { (it as? StableUserMessage)?.content?.firstNonblankInputText() != null }
            }
        if (hasPendingText) return EligibilityProbeResult.NotEligible
        if (!repository.isUnnamedRootEligibleForAutoTitle(agentId, epoch)) return EligibilityProbeResult.NotEligible
        val prepared = if (config.resolveTarget != null) {
            val target = config.resolveTarget.invoke() ?: return EligibilityProbeResult.NotEligible
            PreparedSessionTitle.Resolved(agentId, epoch, text, target)
        } else {
            PreparedSessionTitle.SettingsOnly(agentId, epoch, text, currentSettings)
        }
        return EligibilityProbeResult.Ready(prepared)
    }

    private suspend fun fork(agentId: AgentId, boundary: Long?, epoch: RevertClock?): AgentId {
        // A fork is a new root owned by the caller, not the source's owner.
        access.require(agentId, AgentAction.Derive)
        return mapRevertMismatch(SessionRejectionReason.CACHE_NONCE_MISMATCH) {
            withContext(NonCancellable) {
                try {
                    repository.createAgentFork(agentId, boundary, epoch)?.rootAgentId ?: throw AgentNotFound()
                } catch (failure: AgentForkRejected) {
                    val code = when (failure) {
                        is AgentForkRejected.Running -> SessionRejectionReason.TURN_BUSY
                        is AgentForkRejected.Boundary -> SessionRejectionReason.INVALID_HISTORY_BOUNDARY
                        is AgentForkRejected.Uninitialized -> if (boundary == null) SessionRejectionReason.FORK_NOT_ALLOWED
                        else SessionRejectionReason.INVALID_HISTORY_BOUNDARY
                    }
                    throw AgentOperationRejected(code, checkNotNull(failure.message))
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

private sealed interface EligibilityProbeResult {
    data class Ready(val prepared: PreparedSessionTitle) : EligibilityProbeResult
    data object NotEligible : EligibilityProbeResult
}

private sealed interface TitleGenerationStepResult {
    data object Skipped : TitleGenerationStepResult
    data class Completed(val result: SessionTitleGenerationResult) : TitleGenerationStepResult
}

private fun PreparedSessionTitle.logContext(stage: String): String = when (this) {
    is PreparedSessionTitle.Resolved ->
        titleLogContext(stage, agentId, epoch, target.providerId, target.model, target.reasoningEffort)
    is PreparedSessionTitle.SettingsOnly -> titleLogContext(stage, agentId, epoch, settings)
}

private fun titleLogContext(
    stage: String,
    agentId: AgentId,
    epoch: RevertClock?,
    settings: SessionTitleSettings?,
): String = titleLogContext(stage, agentId, epoch, settings?.providerId, settings?.model, settings?.reasoningEffort)

private fun titleLogContext(
    stage: String,
    agentId: AgentId,
    epoch: RevertClock?,
    providerId: String?,
    model: OpenAiModelId?,
    reasoningEffort: ReasoningEffort?,
): String =
    "stage=$stage, agentId=${agentId.value}, epoch=${epoch?.value}, " +
        "providerId=$providerId, model=${model?.value}, reasoningEffort=$reasoningEffort"

private fun extractOpenAiFailureDiagnostic(failure: Throwable): OpenAiFailureDiagnostic? {
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    var current: Throwable? = failure
    var depth = 0
    while (current != null && depth < MaxOpenAiDiagnosticCauseDepth && seen.add(current)) {
        (current as? OpenAiFailureDiagnosticCarrier)?.failureDiagnostic?.let { return it }
        current = current.cause
        depth += 1
    }
    return null
}

private fun logTitleRejected(context: String, reason: String) {
    val safeReason = reason.protectDiagnosticCredentials().singleLineDiagnostic().boundDiagnostic()
    sessionTitleLogger.warn {
        "Auto session title rejected ($context): $safeReason"
    }
}

private fun logTitleTimeout(context: String, timeout: Duration) {
    sessionTitleLogger.warn {
        "Auto session title timed out after $timeout ($context)"
    }
}

private fun logTitleFailure(
    context: String,
    failure: Throwable,
    sanitizeFailure: (Throwable) -> Throwable,
) {
    val diagnostic = extractOpenAiFailureDiagnostic(failure)
        ?.toString()
        ?.protectDiagnosticCredentials()
        ?.singleLineDiagnostic()
        ?.boundDiagnostic()
    val sanitized = sanitizeFailure(failure)
    sessionTitleLogger.warn(sanitized) {
        if (diagnostic != null) "Auto session title failed ($context, diagnostic=$diagnostic)"
        else "Auto session title failed ($context)"
    }
}
