@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.rpc.server

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.backend.AcpLiveConfigRequiresIdleException
import io.github.stream29.kodex.acp.backend.AcpLlmProvider
import io.github.stream29.kodex.acp.backend.AcpSessionConfigSnapshot
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agenteventbus.AgentEventBus
import io.github.stream29.kodex.agentruntime.contract.AgentRuntime
import io.github.stream29.kodex.agentruntime.contract.AgentStopEvent
import io.github.stream29.kodex.agentruntime.contract.ConcurrentAgentRuntimeResumeException
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstate.contract.KodexAgentStateValue
import io.github.stream29.kodex.agentstate.contract.ResponsesExecutionOptions
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRejection
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.contract.SwitchLlmResult
import io.github.stream29.kodex.agentstate.contract.SwitchReplayFailure
import io.github.stream29.kodex.agentstate.contract.isStableState
import io.github.stream29.kodex.agentstate.impl.KodexAgentStateInvalidTransitionException
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.ObservableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.ControlCommandStorage
import io.github.stream29.kodex.agentstorage.contract.ControlSettlementWrite
import io.github.stream29.kodex.agentstorage.contract.StorageFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalRange
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalSummary
import io.github.stream29.kodex.agentstorage.contract.ext.AskUserAlreadyAnswered
import io.github.stream29.kodex.agentstorage.contract.ext.AskUserEntryNotFound
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlResult
import io.github.stream29.kodex.agentturn.contract.ControlRejection
import io.github.stream29.kodex.agentturn.contract.ControlQueueSnapshot
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.ExecutionRunnerTarget
import io.github.stream29.kodex.agentturn.contract.PendingClearPartiallyCommittedCode
import io.github.stream29.kodex.agentturn.contract.ResumeReason
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.auth.BackendProviderStore
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.OpenAiFailureReason
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.openai.SearchResponse
import io.github.stream29.kodex.openai.client.OpenAiModerationBlockedException
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.rpc.contract.AgentRuntimeRpc
import io.github.stream29.kodex.rpc.models.AgentControlLease
import io.github.stream29.kodex.rpc.models.AgentControlStopResult
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.ExecutionReplayFailure
import io.github.stream29.kodex.rpc.models.GeneratedImagePayload
import io.github.stream29.kodex.rpc.models.ImageGenToolArguments
import io.github.stream29.kodex.rpc.models.Notification
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRejection
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRequest
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionResult
import io.github.stream29.kodex.rpc.models.SubagentSpawnRejection
import io.github.stream29.kodex.rpc.models.SubagentSpawnRequest
import io.github.stream29.kodex.rpc.models.SubagentSpawnResult
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.github.stream29.kodex.utils.rpcexception.AgentCompleted
import io.github.stream29.kodex.utils.rpcexception.AgentNotActive
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.AgentRunFailureReported
import io.github.stream29.kodex.utils.rpcexception.AskAnswerRejected
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import io.github.stream29.kodex.utils.rpcexception.NoMatchException
import io.github.stream29.kodex.utils.rpcexception.SubagentCompletionNoticeFailed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlinx.io.files.Path
import java.util.concurrent.atomic.AtomicReference
import kotlin.uuid.Uuid

internal class BackendAgentRuntimeRpc(
    private val repository: KodexSessionRepository,
    private val eventBus: AgentEventBus,
    private val client: OpenAiClient? = null,
    private val providerStore: BackendProviderStore? = null,
    private val home: Path? = null,
    private val checkAdmission: () -> Unit = {},
    private val subagentSpawner: BackendSubagentSpawner? = null,
    private val archiveSession: suspend (AgentId) -> Unit = { repository.getEntry(it).archive() },
    private val markChildCompleted: suspend (AgentId) -> AgentId? = { error("Subagent persistence is not configured.") },
    turnStore: TurnStore? = null,
    private val persistence: BackendPersistence? = null,
    private val onNotification: (Notification) -> Unit = {},
    activeTextSink: ActiveTextSink? = null,
) : AgentRuntimeRpc, ActiveTextRuntime {
    private val effectiveTurnStore: TurnStore = turnStore ?: repository.turnStore
    private val controls = eventBus.controlSubmission
    private val activeTextSinkRef = AtomicReference(activeTextSink)
    private val viewsMutex = Mutex()
    private val views = mutableMapOf<KodexAgentSession, RuntimeView>()

    init {
        controls.configureLocalRuntime = ::configureControlExecutor
        repository.launch(start = CoroutineStart.UNDISPATCHED) {
            repository.openSessions.collect { sessions ->
                for ((agentId, session) in sessions) {
                    configureControlExecutor(session)
                    getOrCreateView(agentId, session)
                }
            }
        }
    }

    override suspend fun spawnSubagent(request: SubagentSpawnRequest): SubagentSpawnResult = try {
        command(request.source.agentId) {
            checkNotNull(subagentSpawner) { "Subagent persistence is not configured." }.spawn(session, request)
        }
    } catch (_: AgentNotFound) {
        SubagentSpawnResult.Rejected(SubagentSpawnRejection.InvalidSource)
    } catch (_: AgentNotActive) {
        SubagentSpawnResult.Rejected(SubagentSpawnRejection.InvalidSource)
    }

    override suspend fun completeAgent(agentId: AgentId, expectedInvocationId: String?): Unit = command(agentId) {
        if (expectedInvocationId != null && runtime.invocationId != expectedInvocationId) throw AgentNotActive()
        val parent = newWorkAdmission.withLock {
            val record = repository.getAgentRecord(agentId) ?: throw AgentNotFound()
            if (record.parentAgentId == null) {
                archiveSession(record.rootAgentId)
                null
            } else {
                markChildCompleted(agentId)
            }
        } ?: return@command
        try {
            val parentRecord = repository.getAgentRecord(parent)
            if (parentRecord?.parentAgentId != null && parentRecord.completed) return@command
            eventBus.submitSubagentCompletion(parent, agentId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            CompletionLogger.warn(failure) { "Child $agentId is complete, but notifying parent $parent failed." }
            throw SubagentCompletionNoticeFailed()
        }
    }

    private suspend fun requireIncompleteAgent(agentId: AgentId): StoredAgent {
        val record = repository.getAgentRecord(agentId) ?: throw AgentNotFound()
        if (record.parentAgentId != null && record.completed) throw AgentCompleted()
        return record
    }

    private suspend fun submitAndWait(agentId: AgentId, command: TurnControl): ControlResult =
        when (val admission = admitControl(agentId, command)) {
            ControlAdmission.Accepted -> controls.awaitResult(agentId, command)
            is ControlAdmission.AlreadySettled -> admission.result
            ControlAdmission.PayloadConflict -> error("Control command identity conflict.")
        }

    private fun ControlResult.requireApplied(): ControlResult.Applied = when (this) {
        is ControlResult.Applied -> this
        is ControlResult.Rejected -> when (reason) {
            ControlRejection.StaleEpoch -> throw CacheNonceMismatch()
            ControlRejection.InvalidPayload -> throw AgentHistoryBoundaryInvalid(detail ?: "Invalid control payload.")
            ControlRejection.Unsupported -> throw AgentHistoryBoundaryInvalid(detail ?: "Unsupported control.")
            ControlRejection.PreconditionFailed -> throw AgentTurnBusy(detail ?: "Control precondition failed.")
            ControlRejection.ExecutionFailed -> throw IllegalStateException(detail ?: "Control execution failed.")
        }
        ControlResult.Cancelled -> throw CancellationException("Control was cancelled.")
        is ControlResult.OutcomeUnknown -> throw IllegalStateException(detail ?: "Control outcome is unknown.")
    }

    override suspend fun keepAgentAlive(agentId: AgentId) {
        checkAdmission()
        repository.openAgent(agentId) ?: throw AgentNotFound()
    }

    private suspend fun openSession(agentId: AgentId): KodexAgentSession {
        checkAdmission()
        val session = repository.openSessions.value[agentId]
        if (session == null) {
            if (repository.getAgentRecord(agentId) == null) throw AgentNotFound()
            throw AgentNotActive()
        }
        if (!session.coroutineContext.job.isActive) throw AgentNotActive()
        return session
    }

    private suspend fun ensureOpenSession(agentId: AgentId): KodexAgentSession {
        checkAdmission()
        activeLocalSession(agentId)?.let { return it }
        requireExistingAgent(agentId)
        return repository.openAgent(agentId) ?: throw AgentNotFound()
    }

    private suspend fun view(agentId: AgentId): RuntimeView {
        val session = openSession(agentId)
        return getOrCreateView(agentId, session) ?: throw AgentNotActive()
    }

    private suspend fun getOrCreateView(agentId: AgentId, session: KodexAgentSession): RuntimeView? =
        viewsMutex.withLock {
            if (repository.openSessions.value[agentId] !== session || !session.coroutineContext.job.isActive) {
                return@withLock null
            }
            views.getOrPut(session) {
                RuntimeView(agentId, session) { activeTextSinkRef.get() }.also { created ->
                    created.operations.launch { observeIdleAcpConfig(created) }
                    session.launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            created.streams.observeRuntime()
                        } finally {
                            withContext(NonCancellable) {
                                try {
                                    created.streams.close()
                                } finally {
                                    viewsMutex.withLock { views.remove(session) }
                                }
                            }
                        }
                    }
                }
            }
        }

    private suspend fun <T> command(agentId: AgentId, block: suspend RuntimeView.() -> T): T =
        startCommand(agentId, block = block).await()

    private suspend fun <T> startCommand(
        agentId: AgentId, start: CoroutineStart = CoroutineStart.UNDISPATCHED, block: suspend RuntimeView.() -> T,
    ): Deferred<T> {
        currentCoroutineContext().ensureActive()
        val view = view(agentId)
        val currentSession = openSession(agentId)
        if (currentSession !== view.session) throw AgentNotActive()
        return view.operations.async(start = start) {
            checkAdmission()
            if (repository.openSessions.value[agentId] !== view.session || !view.session.coroutineContext.job.isActive) {
                throw AgentNotActive()
            }
            view.block()
        }
    }

    private suspend fun <R> checkedStorage(
        agentId: AgentId,
        nonce: Long,
        block: suspend ObservableKodexAgentStorage.() -> R,
    ): R {
        val session = openSession(agentId)
        val storage = session.storage
        if (storage.cacheNonce.value != nonce) throw CacheNonceMismatch()
        return try {
            storage.block()
        } catch (failure: IllegalStateException) {
            if (!session.coroutineContext.job.isActive) {
                throw AgentNotActive()
            }
            throw failure
        }
    }

    override suspend fun getCacheNonce(agentId: AgentId): Long =
        openSession(agentId).storage.cacheNonce.value

    override fun getCacheNonceFlow(agentId: AgentId): Flow<Long> = flow {
        val session = openSession(agentId)
        emitAll(session.observeActive(checkAdmission, session.storage.cacheNonce))
    }

    override suspend fun getLatestIndex(agentId: AgentId): Int =
        openSession(agentId).storage.latestIndexFlow.value

    override fun getLatestIndexFlow(agentId: AgentId): Flow<Int> = flow {
        val session = openSession(agentId)
        emitAll(session.observeActive(checkAdmission, session.storage.latestIndexFlow))
    }

    override suspend fun countCommitsIn(
        agentId: AgentId,
        cacheNonce: Long,
        fromInclusive: Int,
        toInclusive: Int,
        types: Set<AgentCommitType>,
    ): Int =
        checkedStorage(agentId, cacheNonce) { countCommitsIn(fromInclusive..toInclusive, types) }

    override suspend fun getFirstCommitsIn(
        agentId: AgentId,
        cacheNonce: Long,
        fromInclusive: Int,
        toInclusive: Int,
        types: Set<AgentCommitType>,
        limit: Int,
    ): List<IndexedAgentCommit> =
        checkedStorage(agentId, cacheNonce) { getFirstCommitsIn(fromInclusive..toInclusive, types, limit) }

    override suspend fun getLastCommitsIn(
        agentId: AgentId,
        cacheNonce: Long,
        fromInclusive: Int,
        toInclusive: Int,
        types: Set<AgentCommitType>,
        limit: Int,
    ): List<IndexedAgentCommit> =
        checkedStorage(agentId, cacheNonce) { getLastCommitsIn(fromInclusive..toInclusive, types, limit) }

    override suspend fun summarizeWorkIntervals(
        agentId: AgentId,
        cacheNonce: Long,
        ranges: List<WorkIntervalRange>,
    ): List<WorkIntervalSummary> =
        checkedStorage(agentId, cacheNonce) { summarizeWorkIntervals(ranges) }

    override suspend fun renameSession(agentId: AgentId, name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) {
            throw globalRejection(BusinessErrorCode.INVALID_REQUEST, "Session name must not be blank.")
        }
        ensureOpenSession(agentId)
        command(agentId) {
            val isRoot = repository.getAgentRecord(agentId)?.parentAgentId == null
            while (true) {
                val latest = runtime.storage.latestIndex()
                if (latest < 0) throw AgentNotFound()
                val current = runtime.storage.getSettingsAt(latest)
                if (current.name == trimmed) break
                if (runtime.compareAndSetSettings(current, current.copy(name = trimmed))) break
                yield()
            }
            if (isRoot) {
                withContext(NonCancellable) { repository.markManuallyRenamed(agentId) }
            }
        }
    }

    override suspend fun getAcpConfigOptions(agentId: AgentId): List<AcpConfigOption> =
        openSession(agentId).runtime.acpConfigOptions.value

    override fun getAcpConfigOptionsFlow(agentId: AgentId): Flow<List<AcpConfigOption>> = flow {
        val session = openSession(agentId)
        emitAll(session.observeActive(checkAdmission, session.runtime.acpConfigOptions))
    }

    override suspend fun setAcpConfigOption(
        agentId: AgentId,
        configId: String,
        value: String,
    ): List<AcpConfigOption> {
        requireIncompleteAgent(agentId)
        submitAndWait(agentId, TurnControl.ReconfigureExecution(
            Uuid.generateV7().toString(), controls.targetEpoch(agentId),
            ExecutionConfigurationIntent.Patch.AcpOption(configId, value),
        )).requireApplied()
        return getAcpConfigOptions(agentId)
    }

    private suspend fun admitControl(agentId: AgentId, command: TurnControl): ControlAdmission {
        val patch = (command as? TurnControl.ReconfigureExecution)?.intent as? ExecutionConfigurationIntent.Patch.AcpOption
        val value = patch?.value
        val session = activeLocalSession(agentId)
        if (command is TurnControl.ReconfigureExecution && patch != null && value != null && session != null) {
            val view = getOrCreateView(agentId, session) ?: throw AgentNotActive()
            // The operation belongs to the resident session, not to the caller's HTTP wait.
            return view.operations.async {
                view.acpConfigWrites.withLock {
                    tryLiveAcpConfig(agentId, view, command, patch.id, value)
                        ?: controls.submitControl(agentId, command)
                }
            }.await()
        }
        return controls.submitControl(agentId, command)
    }

    private suspend fun tryLiveAcpConfig(
        agentId: AgentId,
        view: RuntimeView,
        command: TurnControl.ReconfigureExecution,
        id: String,
        value: String,
    ): ControlAdmission? {
        checkAdmission()
        requireIncompleteAgent(agentId)
        val runtime = view.runtime
        val storage = runtime.storage as? ControlCommandStorage ?: return null
        storage.getControlAdmission(command)?.let { return it }
        // Do not replay a pending ID or overtake a configuration already accepted into FIFO.
        if (effectiveTurnStore.listControls(agentId).any {
            it.control.commandId == command.commandId || it.control is TurnControl.ReconfigureExecution
        }) return null
        val turn = runtime.runningTurn.value ?: return null
        val lease = runtime.acquiredTurnId(turn)?.let(::TurnLeaseId) ?: return null
        val owner = storage.currentOwnerFence().takeIf { it.leaseId == lease } ?: return null
        val leaseState = effectiveTurnStore.getTurnState(agentId)
        if (leaseState?.leaseId != lease || leaseState.cancelling) return null
        val frontier = storage.currentFrontier()
        if (frontier.latestIndex < 0 || command.targetEpoch?.let { it != frontier.epoch } == true) return null
        val settings = storage.getSettingsAt(frontier.latestIndex)
        val runner = settings.runner as? AgentRunnerSettings.Acp ?: return null
        val provider = runtime.llmProviders.resolve(settings.cwd, runner.providerConfig) as? AcpLlmProvider ?: return null
        val binding = provider.sessionConfig.value?.takeIf { settings.matchesAcpBinding(it) } ?: return null

        val options = try {
            provider.setLiveConfigOptions(settings, mapOf(id to value))
        } catch (_: AcpLiveConfigRequiresIdleException) {
            // Recheck the exact lease and binding before stopping; never stop a replacement turn.
            val head = storage.currentFrontier()
            if (head.epoch != frontier.epoch || !storage.getSettingsAt(head.latestIndex).matchesAcpBinding(binding)) {
                return null
            }
            when (controls.stop(agentId, lease)) {
                StopResult.Requested -> {
                    val admission = controls.submitControl(agentId, command)
                    if (admission != ControlAdmission.PayloadConflict) {
                        // Accepted writes retain their command ID and settle on the ordinary worker.
                        // Resume even on a definitive rejection: we, not the operator, interrupted the turn.
                        view.operations.launch {
                            val result = when (admission) {
                                is ControlAdmission.AlreadySettled -> admission.result
                                ControlAdmission.Accepted -> controls.awaitResult(agentId, command)
                                ControlAdmission.PayloadConflict -> error("Unreachable conflicting command.")
                            }
                            val current = storage.currentFrontier()
                            if (result !is ControlResult.OutcomeUnknown && current.epoch == frontier.epoch &&
                                storage.getSettingsAt(current.latestIndex).matchesAcpBinding(binding)
                            ) {
                                controls.submitControl(agentId, TurnControl.Resume(
                                    Uuid.generateV7().toString(), current.epoch, reason = ResumeReason.UserRequested,
                                ))
                            }
                        }
                    }
                    return admission
                }
                StopResult.NoActiveLease -> return null
                StopResult.AlreadyRequested, StopResult.LeaseChanged ->
                    throw AgentTurnBusy("The running turn changed before ACP configuration could be applied.")
            }
        }

        // Re-read the frontier/settings under the same local lock as streaming writes. Only the
        // confirmed option is replaced; all other settings may have advanced during the RPC.
        val settlement = runtime.withExecutionSettings {
            val currentFrontier = storage.currentFrontier()
            val current = storage.getSettingsAt(currentFrontier.latestIndex)
            check(currentFrontier.epoch == frontier.epoch && current.matchesAcpBinding(binding)) {
                "ACP configuration changed remotely, but its original history or binding is no longer current."
            }
            val confirmed = options.firstOrNull { it.id == id }?.currentValue ?: value
            val inventory = provider.sessionConfig.value?.takeIf { current.matchesAcpBinding(it) }?.options ?: options
            val currentRunner = current.runner as AgentRunnerSettings.Acp
            val next = current.copy(runner = currentRunner.copy(
                providerConfig = currentRunner.providerConfig.copy(
                    configOverrides = currentRunner.providerConfig.configOverrides + (id to confirmed),
                ),
                lastKnownConfigOptions = inventory,
            ))
            storage.commitIfAt(currentFrontier, owner, command, if (next == current) emptyList() else listOf(listOf(next)))
        }
        return when (settlement) {
            is ControlSettlementWrite.Recorded -> ControlAdmission.AlreadySettled(settlement.result)
            is ControlSettlementWrite.Existing -> ControlAdmission.AlreadySettled(settlement.result)
            ControlSettlementWrite.PayloadConflict -> ControlAdmission.PayloadConflict
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun observeIdleAcpConfig(view: RuntimeView) {
        val runtime = view.runtime
        runtime.latestIndex.map { index ->
            if (index < 0) return@map null
            val settings = runtime.storage.getSettingsAt(index)
            (settings.runner as? AgentRunnerSettings.Acp)?.let { settings.cwd to it.providerConfig.clientConfigId }
        }.distinctUntilChanged().flatMapLatest { binding ->
            val provider = binding?.let { (cwd, clientId) ->
                runtime.llmProviders.resolve(cwd, AgentProviderConfig.Acp(clientId)) as? AcpLlmProvider
            }
            provider?.sessionConfig ?: flowOf(null)
        }.combine(runtime.runningTurn) { snapshot, turn -> snapshot.takeIf { turn == null } }
            .filterNotNull().collect { snapshot ->
                view.acpConfigWrites.withLock {
                    try {
                        runtime.modify { storage ->
                            val frontier = storage.currentFrontier()
                            if (frontier.latestIndex < 0 || runtime.runningTurn.value != null) return@modify
                            val current = storage.getSettingsAt(frontier.latestIndex)
                            if (!current.matchesAcpBinding(snapshot)) return@modify
                            val runner = current.runner as AgentRunnerSettings.Acp
                            if (runner.lastKnownConfigOptions == snapshot.options) return@modify
                            storage.commitIfAt(frontier, listOf(current.copy(runner = runner.copy(
                                lastKnownConfigOptions = snapshot.options,
                            ))))
                            Unit
                        }
                    } catch (_: StorageFrontierMismatchException) {
                        // A concurrent owner changed history; don't apply the old observation.
                    } catch (_: KodexAgentStateInvalidTransitionException) {
                        // A turn started while the idle observation was being delivered.
                    }
                }
            }
    }

    override suspend fun reconfigureAgentExecution(
        agentId: AgentId,
        request: ReconfigureAgentExecutionRequest,
    ): ReconfigureAgentExecutionResult {
        checkAdmission()
        requireIncompleteAgent(agentId)
        val epoch = request.expectNonce?.let {
            it.toLongOrNull() ?: return ReconfigureAgentExecutionResult.Rejected(
                ReconfigureAgentExecutionRejection.BaselineMismatch, "Invalid expectNonce.",
            )
        } ?: controls.targetEpoch(agentId)
        val command = TurnControl.ReconfigureExecution(
            commandId = Uuid.generateV7().toString(),
            targetEpoch = epoch,
            intent = ExecutionConfigurationIntent.Target(
                request.targetCwd, AgentRunnerSettings.fresh(request.targetProviderConfig).toTarget(),
            ),
        )
        return when (val result = submitAndWait(agentId, command)) {
            is ControlResult.Applied -> {
                val storage = controls.storage(agentId) ?: throw AgentNotFound()
                val settings = storage.getSettingsAt(result.commitIndex)
                ReconfigureAgentExecutionResult.Updated(
                    result.commitIndex,
                    settings.cwd,
                    settings.runner,
                    result.executionCompacted ?: false,
                )
            }
            is ControlResult.Rejected -> result.toLegacyReconfigureRejection()
            ControlResult.Cancelled -> ReconfigureAgentExecutionResult.Rejected(
                ReconfigureAgentExecutionRejection.AgentBusy, "Execution reconfiguration was cancelled.",
            )
            is ControlResult.OutcomeUnknown -> throw IllegalStateException(result.detail ?: "Execution reconfiguration outcome is unknown.")
        }
    }

    /** Must run before a worker calls drainControls; the executor never acquires a second lease. */
    internal fun configureControlExecutor(session: KodexAgentSession) {
        val agentId = requireNotNull(session.storage.agentId)
        session.runtime.configureControlExecutor { command ->
            reconfigureExecutionInternal(agentId, session.runtime, command).toControlResult(session.runtime)
        }
    }

    private suspend fun reconfigureExecutionInternal(
        agentId: AgentId,
        runtime: AgentRuntime,
        command: TurnControl.ReconfigureExecution,
    ): ReconfigureAgentExecutionResult {
        val stateVal = runtime.state.value
        if (!stateVal.isStableState || stateVal is KodexAgentStateValue.ToolPending) {
            return ReconfigureAgentExecutionResult.Rejected(
                ReconfigureAgentExecutionRejection.AgentBusy,
                "Cannot reconfigure execution while tools or streaming operations are pending.",
            )
        }
        val storage = runtime.storage
        val frontier = storage.currentFrontier()
        val observedNonce = frontier.epoch
        val expectedNonce = command.targetEpoch
        if (expectedNonce != null && observedNonce != expectedNonce) {
            return ReconfigureAgentExecutionResult.Rejected(
                ReconfigureAgentExecutionRejection.BaselineMismatch,
                "Agent frontier changed before reconfiguration.",
            )
        }
        val latest = frontier.latestIndex
        if (latest < 0) {
            return ReconfigureAgentExecutionResult.Rejected(
                ReconfigureAgentExecutionRejection.Unsupported,
                "Agent storage is not initialized.",
            )
        }
        val unansweredAsks = storage.getAskUsersAt(latest).any { it.answer == null }
        if (unansweredAsks) {
            return ReconfigureAgentExecutionResult.Rejected(
                ReconfigureAgentExecutionRejection.PendingAskUnanswered,
                "Answer pending user questions before reconfiguring execution.",
            )
        }
        val currentSettings = storage.getSettingsAt(latest)
        val responsesTarget = when (val intent = command.intent) {
            is ExecutionConfigurationIntent.Target -> intent.runner
            is ExecutionConfigurationIntent.Patch.Runner -> intent.value
            else -> null
        } as? ExecutionRunnerTarget.Responses
        val inheritedId = (currentSettings.runner.providerConfig as? AgentProviderConfig.Responses)?.providerId
        val targetId = if (responsesTarget != null) {
            val candidate = responsesTarget.providerId ?: inheritedId ?: providerStore?.resolveDefaultExecutionLlmProviderId()
            candidate?.takeIf(String::isNotBlank) ?: return ReconfigureAgentExecutionResult.Rejected(
                ReconfigureAgentExecutionRejection.ProviderUnavailable, "No usable Responses provider matches the target.",
            )
        } else null
        val request = currentSettings.resolveIntent(command.intent, targetId) ?: return ReconfigureAgentExecutionResult.Rejected(
            ReconfigureAgentExecutionRejection.Unsupported, "The configuration patch is not supported by the current runner.",
        )
        val targetEnvId = request.cwd.environmentId
        val crossEnvironment = targetEnvId != currentSettings.cwd.environmentId
        if (crossEnvironment && !isAbsoluteOrHome(request.cwd.path)) {
            return ReconfigureAgentExecutionResult.Rejected(
                ReconfigureAgentExecutionRejection.InvalidPath,
                "Use an absolute path or ~ when changing environments.",
            )
        }

        // Atomically validate target directory on target environment.
        val resolvedCwd = when (
            val dirResult = persistence?.validateEnvironmentDirectory(
                targetEnvId,
                DirectoryQuery(
                    path = request.cwd.path,
                    launchBaseDirectory = if (crossEnvironment) "" else currentSettings.cwd.path,
                    environmentId = targetEnvId,
                ),
            )
        ) {
            is DirectoryValidationResult.Directory -> dirResult.path
            is DirectoryValidationResult.Failure -> return ReconfigureAgentExecutionResult.Rejected(
                dirResult.reason.toReconfigureRejection(),
                "Working directory '${request.cwd.path}' is invalid on '$targetEnvId': ${dirResult.reason}.",
            )
            null -> {
                if (persistence != null) {
                    return ReconfigureAgentExecutionResult.Rejected(
                        ReconfigureAgentExecutionRejection.EnvironmentOffline,
                        "Environment '$targetEnvId' is offline.",
                    )
                }
                request.cwd.path
            }
        }

        // Validate target runner availability and environment consistency.
        val targetRunner = when (val requested = request.runner) {
            is AgentRunnerSettings.Responses -> requested
            is AgentRunnerSettings.Acp -> when (
                val binding = persistence?.acpClientConfigService.resolveBinding(requested.providerConfig.clientConfigId, targetEnvId)
            ) {
                is AcpClientBinding.Valid -> requested.copy(
                    providerConfig = requested.providerConfig.copy(
                        configOverrides = binding.config.defaults + requested.providerConfig.configOverrides,
                    ),
                )
                is AcpClientBinding.Unknown -> return ReconfigureAgentExecutionResult.Rejected(
                    ReconfigureAgentExecutionRejection.AcpClientUnavailable, binding.message,
                )
                is AcpClientBinding.EnvironmentMismatch -> return ReconfigureAgentExecutionResult.Rejected(
                    ReconfigureAgentExecutionRejection.AcpEnvironmentMismatch, binding.message,
                )
                AcpClientBinding.Unavailable -> return ReconfigureAgentExecutionResult.Rejected(
                    ReconfigureAgentExecutionRejection.Unsupported, AcpClientBinding.Unavailable.message,
                )
            }
        }
        if (targetRunner is AgentRunnerSettings.Responses &&
            providerStore != null && providerStore.resolveLlmExecutionTarget(targetRunner.providerConfig.providerId) == null
        ) {
            return ReconfigureAgentExecutionResult.Rejected(
                ReconfigureAgentExecutionRejection.ProviderUnavailable,
                "Target LLM provider '${targetRunner.providerConfig.providerId}' is unavailable.",
            )
        }

        val targetCwd = AgentCwd(targetEnvId, resolvedCwd)

        // A live ACP setter must be executed by the worker, under its terminal-control scope.
        val acpOption = command.intent as? ExecutionConfigurationIntent.Patch.AcpOption
        val optionValue = acpOption?.value
        if (acpOption != null && optionValue != null) {
            runtime.setAcpConfigOption(acpOption.id, optionValue)
            val committed = storage.currentFrontier().latestIndex
            val settings = storage.getSettingsAt(committed)
            return ReconfigureAgentExecutionResult.Updated(
                commitIndex = committed,
                workspace = settings.cwd,
                runner = settings.runner,
                compacted = false,
            )
        }

        val switched = runtime.switchLlm(
            SwitchLlmRequest(
                cwd = targetCwd,
                providerConfig = targetRunner.providerConfig,
                expectedEpoch = command.expectedEpoch,
                responsesOptions = (targetRunner as? AgentRunnerSettings.Responses)?.run {
                    ResponsesExecutionOptions(
                        reasoningSummary, reasoningContext, toolChoice, parallelToolCalls, include, text, promptCacheKey,
                    )
                },
            ),
        )
        if (switched is SwitchLlmResult.Rejected) {
            switched.replayFailure?.let { replay ->
                val (failure, message) = when (replay) {
                    SwitchReplayFailure.IncompatibleHistory -> ExecutionReplayFailure.IncompatibleHistory to
                        "The target cannot replay the retained session history."
                    SwitchReplayFailure.UnreadableNativeCheckpoint -> ExecutionReplayFailure.UnreadableNativeCheckpoint to
                        "The target cannot read the retained native checkpoint."
                    SwitchReplayFailure.ContextBudgetExceeded -> ExecutionReplayFailure.ContextBudgetExceeded to
                        "The retained session history exceeds the target's context budget."
                }
                return ReconfigureAgentExecutionResult.Rejected(
                    ReconfigureAgentExecutionRejection.Unsupported, switched.detail ?: message, failure,
                )
            }
            return ReconfigureAgentExecutionResult.Rejected(
                when (switched.reason) {
                    SwitchLlmRejection.StaleEpoch, SwitchLlmRejection.FrontierChanged ->
                        ReconfigureAgentExecutionRejection.BaselineMismatch
                    SwitchLlmRejection.InvalidState, SwitchLlmRejection.PendingTools ->
                        ReconfigureAgentExecutionRejection.AgentBusy
                    SwitchLlmRejection.UnansweredAsk -> ReconfigureAgentExecutionRejection.PendingAskUnanswered
                    SwitchLlmRejection.TargetUnavailable -> when (targetRunner) {
                        is AgentRunnerSettings.Responses -> ReconfigureAgentExecutionRejection.ProviderUnavailable
                        is AgentRunnerSettings.Acp -> ReconfigureAgentExecutionRejection.AcpClientUnavailable
                    }
                    SwitchLlmRejection.MigrationFailed -> ReconfigureAgentExecutionRejection.CompactionFailed
                    SwitchLlmRejection.Unsupported -> ReconfigureAgentExecutionRejection.Unsupported
                },
                switched.detail,
            )
        }
        switched as SwitchLlmResult.Applied
        if (crossEnvironment) {
            withContext(NonCancellable) {
                runCatching {
                    persistence?.onAgentEnvironmentChanged(agentId, currentSettings.cwd.environmentId, targetEnvId)
                }
            }
        }
        val settings = storage.getSettingsAt(switched.commitIndex)
        return ReconfigureAgentExecutionResult.Updated(
            commitIndex = switched.commitIndex,
            workspace = settings.cwd,
            runner = settings.runner,
            compacted = switched.compacted,
        )
    }

    override suspend fun compareAndSetSettings(
        agentId: AgentId,
        expect: KodexAgentSettings,
        update: KodexAgentSettings,
    ): Boolean =
        command(agentId) {
            val changed = runtime.compareAndSetSettings(expect, update)
            if (changed && update.name != expect.name && repository.getAgentRecord(agentId)?.parentAgentId == null) {
                withContext(NonCancellable) { repository.markManuallyRenamed(agentId) }
            }
            changed
        }

    override fun attachActiveTextSink(sink: ActiveTextSink) {
        activeTextSinkRef.set(sink)
    }

    override suspend fun getStateSnapshot(agentId: AgentId): AgentStateSnapshot =
        view(agentId).streams.getStateSnapshot()

    override fun getStateSnapshotFlow(agentId: AgentId): Flow<AgentStateSnapshot> = flow {
        val view = view(agentId)
        emitAll(view.session.observeActive(checkAdmission, view.streams.stateSnapshotFlow()))
    }

    override suspend fun getState(agentId: AgentId): AgentStateValue =
        view(agentId).streams.getState()

    override fun getStateFlow(agentId: AgentId): Flow<AgentStateValue> = flow {
        val view = view(agentId)
        emitAll(view.session.observeActive(checkAdmission, view.streams.stateFlow()))
    }

    override fun currentFlow(agentId: AgentId, nonce: Long): Flow<AgentStreamEvent> = flow {
        val view = view(agentId)
        if (view.streams.currentOutput() != nonce) throw NoMatchException()
        emitAll(view.session.observeActive(checkAdmission, view.streams.outputFlow(nonce)))
    }

    private fun activeLocalSession(agentId: AgentId): KodexAgentSession? =
        repository.openSessions.value[agentId]?.takeIf { it.coroutineContext.job.isActive }

    private suspend fun requireExistingAgent(agentId: AgentId) {
        checkAdmission()
        if (repository.getAgentRecord(agentId) == null) throw AgentNotFound()
    }

    private fun <T> observeTurnStore(
        agentId: AgentId,
        source: (KodexAgentSession?) -> Flow<T>,
    ): Flow<T> = flow {
        checkAdmission()
        val session = activeLocalSession(agentId)
        if (session != null) {
            emitAll(session.observeActive(checkAdmission, source(session)))
        } else {
            if (repository.getAgentRecord(agentId) == null) throw AgentNotFound()
            emitAll(source(null))
        }
    }

    private suspend inline fun <T> translateAskErrors(block: () -> T): T = try {
        block()
    } catch (_: AskUserEntryNotFound) {
        throw AskAnswerRejected(alreadyAnswered = false)
    } catch (_: AskUserAlreadyAnswered) {
        throw AskAnswerRejected(alreadyAnswered = true)
    }

    override suspend fun submit(agentId: AgentId, content: List<ContentItem>, expectedInvocationId: String?) {
        checkAdmission()
        requireIncompleteAgent(agentId)
        if (content.isEmpty()) return
        val session = activeLocalSession(agentId)
        if (expectedInvocationId != null && session?.runtime?.invocationId != expectedInvocationId) throw AgentNotActive()
        val caller = currentCoroutineContext()[AuthenticatedAgentCaller]
        suspend fun submitMessage() {
            if (caller == null) {
                if (session == null) eventBus.submitUserMessage(agentId, content)
                else eventBus.submitUserMessage(session, content)
                return
            }
            val command = TurnControl.Steer(
                Uuid.generateV7().toString(), controls.targetEpoch(agentId),
                listOf(StableUserMessage(content).withVerifiedAuthor(caller)),
            )
            requireIncompleteAgent(agentId)
            check(controls.submitControl(agentId, command) != ControlAdmission.PayloadConflict)
        }
        if (session != null) {
            val view = getOrCreateView(agentId, session) ?: throw AgentNotActive()
            view.newWorkAdmission.withLock {
                requireIncompleteAgent(agentId)
                submitMessage()
            }
        } else {
            submitMessage()
        }
    }

    private suspend fun StableUserMessage.withVerifiedAuthor(caller: AuthenticatedAgentCaller?): StableUserMessage {
        if (caller == null) return copy(authorAgentId = null, authorName = null)
        val source = activeLocalSession(caller.agentId)?.takeIf { it.runtime.invocationId == caller.invocationId }
            ?: throw AgentNotActive()
        val frontier = source.storage.currentFrontier()
        if (frontier.latestIndex < 0) throw AgentNotActive()
        val name = source.storage.getSettingsAt(frontier.latestIndex).name
        return copy(authorAgentId = caller.agentId, authorName = name)
    }

    override suspend fun submitAskUserAnswer(
        agentId: AgentId,
        askId: AskId,
        response: RequestUserInputResponse,
    ): Unit = translateAskErrors {
        if (activeLocalSession(agentId) == null) {
            requireExistingAgent(agentId)
            repository.openAgent(agentId) ?: throw AgentNotFound()
        }
        command(agentId) {
            eventBus.submitAskUserAnswer(agentId, askId, response)
        }
    }

    override suspend fun getPendingSteer(agentId: AgentId): List<AgentCommit.Steerable> {
        requireExistingAgent(agentId)
        return effectiveTurnStore.listPendingSteers(agentId)
    }

    override fun getPendingSteerFlow(agentId: AgentId): Flow<List<AgentCommit.Steerable>> =
        observeTurnStore(agentId) {
            effectiveTurnStore.subscribePendingSteers(agentId).distinctUntilChanged()
        }

    override suspend fun createAskUser(
        agentId: AgentId,
        arguments: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode,
    ): AskUserEntry =
        command(agentId) {
            val currentSettings = runtime.storage.getSettingsAt(runtime.storage.latestIndex())
            if (currentSettings.requestUserInputMode != RequestUserInputMode.AskUser) {
                throw AgentAskDisabled("Asking the user is disabled when RequestUserInputMode is NoQuestion.")
            }
            val entry = runtime.createAskUser(arguments, deliveryMode)
            onNotification(Notification.AskUserCreated(session.rootAgentId, entry, agentId))
            entry
        }

    override suspend fun awaitAskUserAnswer(
        agentId: AgentId,
        askId: AskId,
    ): RequestUserInputResponse {
        val session = ensureOpenSession(agentId)
        val storage = session.storage
        return session.observeActive(checkAdmission, storage.latestIndexFlow)
            .mapNotNull { latest ->
                if (latest < 0) return@mapNotNull null
                val entry = storage.getAskUsersAt(latest).firstOrNull { it.askId == askId }
                    ?: throw AskAnswerRejected(alreadyAnswered = false)
                entry.answer?.response
            }
            .first()
    }

    override suspend fun runWebSearch(
        agentId: AgentId,
        commands: SearchCommands,
    ): SearchResponse =
        command(agentId) {
            val openAi = client ?: throw AgentProviderUnavailable("OpenAiClient is not configured on BackendAgentRuntimeRpc.")
            val target = providerStore?.let { store ->
                store.resolveWebSearchTarget()
                    ?: throw AgentProviderUnavailable("No Web Search provider is configured in Settings > Providers > Tool routing.")
            }
            val currentSettings = runtime.storage.getSettingsAt(runtime.storage.latestIndex())
            val sessionId = currentSettings.threadId
                .ifEmpty { currentSettings.firstWindowId.ifEmpty { "agent:${session.rootAgentId}" } }
            openAi.searchForCli(
                commands = commands,
                sessionId = sessionId,
                model = DefaultWebSearchModel,
                target = target,
            )
        }

    override suspend fun generateImage(
        agentId: AgentId,
        arguments: ImageGenToolArguments,
    ): GeneratedImagePayload =
        command(agentId) {
            val openAi = client ?: throw AgentProviderUnavailable("OpenAiClient is not configured on BackendAgentRuntimeRpc.")
            val routed = providerStore?.let { store ->
                store.resolveImageTarget()
                    ?: throw AgentProviderUnavailable("No Image Generation provider is configured in Settings > Providers > Tool routing.")
            }
            openAi.generateImageForCli(
                arguments = arguments,
                imageModel = routed?.second,
                target = routed?.first,
            )
        }

    override suspend fun resume(agentId: AgentId) {
        checkAdmission()
        requireIncompleteAgent(agentId)
        val session = ensureOpenSession(agentId)
        if (session.runtime.runningTurn.value != null || effectiveTurnStore.getTurnState(agentId) != null) {
            throw ConcurrentAgentRuntimeResumeException()
        }
        coroutineScope {
            val failure = CompletableDeferred<AgentStopEvent.UnhandledError>()
            val turnJob = CompletableDeferred<kotlinx.coroutines.Job>()
            val observation = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                launch(start = CoroutineStart.UNDISPATCHED) {
                    session.runtime.runningTurn.collect { job ->
                        if (job != null) turnJob.complete(job)
                    }
                }
                session.runtime.stopEvents.collect { event ->
                    if (event is AgentStopEvent.UnhandledError) failure.complete(event)
                }
            }
            try {
                val command = TurnControl.Resume(
                    Uuid.generateV7().toString(), controls.targetEpoch(agentId), reason = ResumeReason.UserRequested,
                )
                submitAndWait(agentId, command).requireApplied()
                // The durable Resume receipt confirms its queue effect, not completion of the
                // inference obligation. Preserve this legacy API's blocking behavior by waiting
                // for the runtime job that consumed the command (or the exact lease remotely),
                // and retain its original failure as a suppressed cause of the redacted RPC error.
                val activeJob = turnJob.takeIf { it.isCompleted }?.await() ?: session.runtime.runningTurn.value
                if (activeJob != null) {
                    val completion = CompletableDeferred<Throwable?>()
                    activeJob.invokeOnCompletion { cause -> completion.complete(cause) }
                    activeJob.join()
                    val cause = completion.await()
                    if (cause is CancellationException) throw cause
                    // The worker can handle the exception and finish its Job normally after the
                    // runtime published a failure. Job completion is not the inference outcome.
                    if (failure.isCompleted) {
                        throw AgentRunFailureReported(failure.await().message).also { reported ->
                            if (cause != null && cause !== reported) reported.addSuppressed(cause)
                        }
                    }
                    if (cause != null) throw cause
                } else {
                    effectiveTurnStore.getTurnState(agentId)?.let { lease ->
                        effectiveTurnStore.subscribeTurnState(agentId).first { it?.leaseId != lease.leaseId }
                    }
                    if (failure.isCompleted) throw AgentRunFailureReported(failure.await().message)
                }
            } finally {
                observation.cancelAndJoin()
            }
        }
    }

    override suspend fun forcedCompact(agentId: AgentId): Int {
        requireExistingAgent(agentId)
        return when (val result = submitAndWait(
            agentId, TurnControl.Compact(Uuid.generateV7().toString(), controls.targetEpoch(agentId)),
        )) {
            is ControlResult.Applied -> result.commitIndex
            is ControlResult.Rejected -> {
                val failureCode = result.failureCode
                if (failureCode?.startsWith("OPENAI_MODERATION_BLOCKED:") == true) {
                    val reason = failureCode.substringAfter(':').takeIf(String::isNotEmpty)
                        ?.let { runCatching { OpenAiFailureReason.valueOf(it) }.getOrNull() }
                    throw OpenAiModerationBlockedException(reason)
                }
                throw IllegalStateException(result.detail ?: "Manual compaction was rejected: ${result.reason}.")
            }
            ControlResult.Cancelled -> throw IllegalStateException("Manual compaction was cancelled.")
            is ControlResult.OutcomeUnknown ->
                throw IllegalStateException(result.detail ?: "Manual compaction outcome is unknown.")
        }
    }

    override suspend fun requestResume(agentId: AgentId): Boolean {
        checkAdmission()
        requireIncompleteAgent(agentId)
        if (activeLocalSession(agentId)?.runtime?.runningTurn?.value != null ||
            effectiveTurnStore.getTurnState(agentId) != null
        ) return false
        val frontier = controls.frontier(agentId)
        if (frontier != null && frontier.latestIndex <= 0) return false
        val command = TurnControl.Resume(
            Uuid.generateV7().toString(), controls.targetEpoch(agentId), reason = ResumeReason.UserRequested,
        )
        return when (val result = submitAndWait(agentId, command)) {
            is ControlResult.Applied -> true
            is ControlResult.Rejected, ControlResult.Cancelled -> false
            is ControlResult.OutcomeUnknown -> throw IllegalStateException(result.detail ?: "Resume outcome is unknown.")
        }
    }

    override suspend fun clearPending(agentId: AgentId): Int {
        requireExistingAgent(agentId)
        val result = submitAndWait(
            agentId, TurnControl.ClearPending(Uuid.generateV7().toString(), controls.targetEpoch(agentId)),
        )
        if (result is ControlResult.Rejected && result.failureCode == PendingClearPartiallyCommittedCode) {
            throw AgentPendingClearPartiallyCommitted(IllegalStateException("Pending clear did not finish."))
        }
        return result.requireApplied().commitIndex
    }

    override suspend fun revertHistory(
        agentId: AgentId,
        untilExclusive: Int,
        expectedCacheNonce: Long,
    ) {
        requireExistingAgent(agentId)
        submitAndWait(
            agentId, TurnControl.Revert(Uuid.generateV7().toString(), expectedCacheNonce, untilExclusive),
        ).requireApplied()
    }

    override suspend fun getRunningTurn(agentId: AgentId): Boolean {
        checkAdmission()
        val localSession = activeLocalSession(agentId)
        if (localSession == null && repository.getAgentRecord(agentId) == null) throw AgentNotFound()
        return localSession?.runtime?.runningTurn?.value != null || effectiveTurnStore.getTurnState(agentId) != null
    }

    override fun getRunningTurnFlow(agentId: AgentId): Flow<Boolean> =
        observeTurnStore(agentId) { session ->
            val storeFlow = effectiveTurnStore.subscribeTurnState(agentId).map { it != null }.distinctUntilChanged()
            if (session != null) {
                combine(session.runtime.runningTurn.map { it != null }, storeFlow) { local, remote ->
                    local || remote
                }.distinctUntilChanged()
            } else {
                storeFlow
            }
        }

    override suspend fun cancelRunningTurn(agentId: AgentId) {
        checkAdmission()
        requireExistingAgent(agentId)
        val runtime = activeLocalSession(agentId)?.runtime
        val localTurn = runtime?.runningTurn?.value
        if (localTurn != null) {
            // A replacement lease may already exist. Stop only the lease associated with the
            // captured local job, and cancel that job even if it no longer owns the lease.
            val leaseId = runtime.acquiredTurnId(localTurn)?.let(::TurnLeaseId)
            controls.stop(agentId, leaseId)
            localTurn.cancel()
            return
        }
        controls.stop(agentId)
    }

    override suspend fun submitControl(
        agentId: AgentId,
        command: TurnControl,
        expectedInvocationId: String?,
    ): ControlAdmission {
        if (command is TurnControl.Steer) {
            val child = repository.getAgentRecord(agentId)?.parentAgentId != null
            if (child || expectedInvocationId != null) {
                val session = activeLocalSession(agentId)
                if (expectedInvocationId == null || session?.runtime?.invocationId != expectedInvocationId) {
                    throw AgentNotActive()
                }
            }
        } else if (expectedInvocationId != null) {
            throw AgentNotActive()
        }
        val trusted = if (command is TurnControl.Steer) {
            val caller = currentCoroutineContext()[AuthenticatedAgentCaller]
            command.copy(events = command.events.map { event ->
                if (event is StableUserMessage) event.withVerifiedAuthor(caller) else event
            })
        } else command
        return admitControl(agentId, trusted)
    }

    override fun observeControls(agentId: AgentId): Flow<ControlQueueSnapshot> =
        controls.observeControls(agentId)

    override suspend fun getControlResult(agentId: AgentId, commandId: String): ControlResult? {
        requireExistingAgent(agentId)
        return controls.getControlResult(agentId, commandId)
    }

    override suspend fun getControlLease(agentId: AgentId): AgentControlLease? {
        requireExistingAgent(agentId)
        return effectiveTurnStore.getTurnState(agentId)?.toRpcLease()
    }

    override fun observeControlLease(agentId: AgentId): Flow<AgentControlLease?> =
        observeTurnStore(agentId) {
            effectiveTurnStore.subscribeTurnState(agentId).map { it?.toRpcLease() }.distinctUntilChanged()
        }

    override suspend fun stopTurn(
        agentId: AgentId,
        expectedLeaseId: TurnLeaseId?,
    ): AgentControlStopResult {
        requireExistingAgent(agentId)
        return when (controls.stop(agentId, expectedLeaseId)) {
            StopResult.Requested -> AgentControlStopResult.Requested
            StopResult.AlreadyRequested -> AgentControlStopResult.AlreadyRequested
            StopResult.NoActiveLease -> AgentControlStopResult.NoActiveLease
            StopResult.LeaseChanged -> AgentControlStopResult.LeaseChanged
        }
    }
}

private fun io.github.stream29.kodex.agentturn.contract.TurnLeaseState.toRpcLease(): AgentControlLease =
    AgentControlLease(leaseId = leaseId, cancelling = cancelling)

private fun DirectoryQueryFailure.toReconfigureRejection(): ReconfigureAgentExecutionRejection = when (this) {
    DirectoryQueryFailure.UnknownEnvironment -> ReconfigureAgentExecutionRejection.UnknownEnvironment
    DirectoryQueryFailure.EnvironmentOffline -> ReconfigureAgentExecutionRejection.EnvironmentOffline
    DirectoryQueryFailure.EnvironmentRevoked -> ReconfigureAgentExecutionRejection.EnvironmentRevoked
    DirectoryQueryFailure.NotDirectory -> ReconfigureAgentExecutionRejection.NotDirectory
    DirectoryQueryFailure.InvalidPath -> ReconfigureAgentExecutionRejection.InvalidPath
    else -> ReconfigureAgentExecutionRejection.DirectoryUnavailable
}

private data class ResolvedExecution(val cwd: AgentCwd, val runner: AgentRunnerSettings)

private fun KodexAgentSettings.matchesAcpBinding(snapshot: AcpSessionConfigSnapshot): Boolean {
    val acp = runner as? AgentRunnerSettings.Acp ?: return false
    return cwd.path == snapshot.cwd && acp.providerConfig.clientConfigId == snapshot.clientConfigId &&
        acp.externalSessionId == snapshot.externalSessionId
}

/** The worker resolves field patches against committed settings, never a frontend's stale snapshot. */
private fun KodexAgentSettings.resolveIntent(intent: ExecutionConfigurationIntent, targetId: String?): ResolvedExecution? {
    if (intent is ExecutionConfigurationIntent.Target) {
        return ResolvedExecution(intent.cwd, intent.runner.toSettings(targetId))
    }
    val responses = runner as? AgentRunnerSettings.Responses
    val acp = runner as? AgentRunnerSettings.Acp
    val targetRunner = when (intent) {
        is ExecutionConfigurationIntent.Target -> error("Target handled above.")
        is ExecutionConfigurationIntent.Patch.Model -> responses?.let { it.copy(providerConfig = it.providerConfig.copy(model = intent.value)) }
        is ExecutionConfigurationIntent.Patch.Provider -> responses?.let {
            val id = intent.value ?: it.providerConfig.providerId
            if (id.isBlank()) null else it.copy(providerConfig = it.providerConfig.copy(providerId = id))
        }
        is ExecutionConfigurationIntent.Patch.ReasoningOptions -> responses?.let {
            it.copy(
                providerConfig = it.providerConfig.copy(reasoningEffort = intent.value.effort),
                reasoningSummary = intent.value.summary,
                reasoningContext = intent.value.context,
            )
        }
        is ExecutionConfigurationIntent.Patch.Tier -> responses?.let { it.copy(providerConfig = it.providerConfig.copy(serviceTier = intent.value)) }
        is ExecutionConfigurationIntent.Patch.Tools -> responses?.copy(toolChoice = intent.value)
        is ExecutionConfigurationIntent.Patch.ParallelToolCalls -> responses?.copy(parallelToolCalls = intent.value)
        is ExecutionConfigurationIntent.Patch.Includes -> responses?.copy(include = intent.value)
        is ExecutionConfigurationIntent.Patch.Text -> responses?.copy(text = intent.value)
        is ExecutionConfigurationIntent.Patch.PromptCacheKey -> responses?.copy(promptCacheKey = intent.value)
        is ExecutionConfigurationIntent.Patch.AcpOption -> acp?.let {
            val value = intent.value
            val overrides = it.providerConfig.configOverrides
            it.copy(providerConfig = it.providerConfig.copy(
                configOverrides = if (value == null) overrides - intent.id else overrides + (intent.id to value),
            ))
        }
        is ExecutionConfigurationIntent.Patch.Runner -> intent.value.toSettings(targetId)
        is ExecutionConfigurationIntent.Patch.Environment,
        is ExecutionConfigurationIntent.Patch.WorkingDirectory -> runner
    } ?: return null
    val targetEnvironment = (intent as? ExecutionConfigurationIntent.Patch.Environment)?.value ?: cwd.environmentId
    val targetCwd = (intent as? ExecutionConfigurationIntent.Patch.WorkingDirectory)?.value ?: cwd.path
    if (targetEnvironment.isBlank() || targetCwd.isBlank()) return null
    return ResolvedExecution(AgentCwd(targetEnvironment, targetCwd), targetRunner)
}

private fun AgentRunnerSettings.toTarget(): ExecutionRunnerTarget = when (this) {
    is AgentRunnerSettings.Responses -> ExecutionRunnerTarget.Responses(
        providerConfig.model, providerConfig.providerId, reasoning, providerConfig.serviceTier,
        toolChoice, parallelToolCalls, include, text, promptCacheKey,
    )
    is AgentRunnerSettings.Acp -> ExecutionRunnerTarget.Acp(providerConfig.clientConfigId, providerConfig.configOverrides)
}

private fun ExecutionRunnerTarget.toSettings(targetId: String?): AgentRunnerSettings = when (this) {
    is ExecutionRunnerTarget.Responses -> AgentRunnerSettings.Responses(
        providerConfig = AgentProviderConfig.Responses(checkNotNull(targetId), model, reasoning.effort, serviceTier),
        reasoningSummary = reasoning.summary, reasoningContext = reasoning.context,
        toolChoice = toolChoice, parallelToolCalls = parallelToolCalls, include = include,
        text = text, promptCacheKey = promptCacheKey,
    )
    is ExecutionRunnerTarget.Acp -> AgentRunnerSettings.Acp(AgentProviderConfig.Acp(clientConfigId, configOverrides))
}

private suspend fun ReconfigureAgentExecutionResult.toControlResult(runtime: AgentRuntime): ControlResult = when (this) {
    is ReconfigureAgentExecutionResult.Updated -> ControlResult.Applied(
        runtime.storage.currentFrontier().epoch, commitIndex, executionCompacted = compacted,
    )
    is ReconfigureAgentExecutionResult.Rejected -> ControlResult.Rejected(
        reason = if (replayFailure != null) ControlRejection.PreconditionFailed else when (reason) {
            ReconfigureAgentExecutionRejection.BaselineMismatch -> ControlRejection.StaleEpoch
            ReconfigureAgentExecutionRejection.InvalidPath -> ControlRejection.InvalidPayload
            ReconfigureAgentExecutionRejection.Unsupported -> ControlRejection.Unsupported
            else -> ControlRejection.PreconditionFailed
        },
        detail = if (replayFailure == null) "${reason.name}:${message.orEmpty()}" else message,
        failureCode = replayFailure?.let { "DIRECT_REPLAY:${it.name}" },
    )
}

private fun ControlResult.Rejected.toLegacyReconfigureRejection(): ReconfigureAgentExecutionResult.Rejected {
    if (failureCode?.startsWith("DIRECT_REPLAY:") == true) {
        val failure = ExecutionReplayFailure.entries.firstOrNull { it.name == failureCode?.substringAfter(':') }
        return ReconfigureAgentExecutionResult.Rejected(ReconfigureAgentExecutionRejection.Unsupported, detail, failure)
    }
    val legacyReason = detail?.substringBefore(':')?.let { name ->
        ReconfigureAgentExecutionRejection.entries.firstOrNull { it.name == name }
    }
    return ReconfigureAgentExecutionResult.Rejected(
        legacyReason ?: when (reason) {
            ControlRejection.StaleEpoch -> ReconfigureAgentExecutionRejection.BaselineMismatch
            ControlRejection.InvalidPayload -> ReconfigureAgentExecutionRejection.InvalidPath
            ControlRejection.Unsupported -> ReconfigureAgentExecutionRejection.Unsupported
            ControlRejection.PreconditionFailed -> ReconfigureAgentExecutionRejection.AgentBusy
            ControlRejection.ExecutionFailed -> ReconfigureAgentExecutionRejection.Unsupported
        },
        if (legacyReason != null) detail?.substringAfter(':')?.ifBlank { null } else detail,
    )
}

internal fun <T> KodexAgentSession.observeActive(
    checkAdmission: () -> Unit,
    source: Flow<T>,
): Flow<T> = channelFlow {
    checkAdmission()
    val sessionJob = this@observeActive.coroutineContext.job
    if (!sessionJob.isActive) throw AgentNotActive()
    val deactivated = CompletableDeferred<Unit>()
    val completionHandle = sessionJob.invokeOnCompletion {
        deactivated.complete(Unit)
    }
    val watcher = launch {
        deactivated.await()
        throw AgentNotActive()
    }
    try {
        if (!sessionJob.isActive) throw AgentNotActive()
        source.collect { send(it) }
        if (!sessionJob.isActive) throw AgentNotActive()
    } finally {
        completionHandle.dispose()
        watcher.cancel()
    }
}

private val CompletionLogger = KotlinLogging.logger("SubagentCompletion")

private class RuntimeView(
    agentId: AgentId,
    val session: KodexAgentSession,
    activeTextSinkProvider: () -> ActiveTextSink?,
) {
    val operations: CoroutineScope = session.supervisorChildScope()
    val runtime: AgentRuntime get() = session.runtime
    val newWorkAdmission = Mutex()
    val acpConfigWrites = Mutex()
    val streams = RuntimeStreams(session, operations, agentId, activeTextSinkProvider)
}
