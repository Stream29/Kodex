@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.rpc.server

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agenteventbus.AgentEventBus
import io.github.stream29.kodex.agentruntime.contract.AgentResumeNotAdmittedException
import io.github.stream29.kodex.agentruntime.contract.AgentRuntime
import io.github.stream29.kodex.agentruntime.contract.ConcurrentAgentRuntimeResumeException
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstate.contract.KodexAgentStateValue
import io.github.stream29.kodex.agentstate.contract.clearPending
import io.github.stream29.kodex.agentstate.contract.forcedCompact
import io.github.stream29.kodex.agentstate.contract.isStableState
import io.github.stream29.kodex.agentstate.impl.buildDeterministicPlaintextSummary
import io.github.stream29.kodex.agentstate.impl.projectPlaintextHistoryForCompaction
import io.github.stream29.kodex.agentstate.impl.readPlaintextCommitsForHandoff
import io.github.stream29.kodex.agentstate.impl.requestLocalCompactionSummary
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.contract.ObservableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.StorageFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalRange
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalSummary
import io.github.stream29.kodex.agentstorage.contract.ext.AskUserAlreadyAnswered
import io.github.stream29.kodex.agentstorage.contract.ext.AskUserEntryNotFound
import io.github.stream29.kodex.agentstorage.contract.ext.activeMessageWindowAt
import io.github.stream29.kodex.agentstorage.contract.ext.buildCompactionRetainedItems
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.auth.BackendProviderStore
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.openai.SearchResponse
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.rpc.contract.AgentRuntimeRpc
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.rpc.models.AgentWorkspaceSnapshot
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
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
    private val hasSharedTurnStore: Boolean = turnStore != null
    private val activeTextSinkRef = AtomicReference(activeTextSink)
    private val viewsMutex = Mutex()
    private val views = mutableMapOf<KodexAgentSession, RuntimeView>()

    init {
        repository.launch(start = CoroutineStart.UNDISPATCHED) {
            repository.openSessions.collect { sessions ->
                for ((agentId, session) in sessions) getOrCreateView(agentId, session)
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
        ensureOpenSession(agentId)
        return command(agentId) {
            runtime.setAcpConfigOption(configId, value)
        }
    }

    override suspend fun reconfigureAgentExecution(
        agentId: AgentId,
        request: ReconfigureAgentExecutionRequest,
    ): ReconfigureAgentExecutionResult {
        ensureOpenSession(agentId)
        return command(agentId) {
            exclusive {
                reconfigureExecutionInternal(agentId, request)
            }
        }
    }

    private suspend fun RuntimeView.reconfigureExecutionInternal(
        agentId: AgentId,
        request: ReconfigureAgentExecutionRequest,
    ): ReconfigureAgentExecutionResult {
        if (runtime.runningTurn.value != null || effectiveTurnStore.getTurnState(agentId) != null) {
            return ReconfigureAgentExecutionResult.Rejected(
                ReconfigureAgentExecutionRejection.AgentBusy,
                "Cannot reconfigure execution while a turn is running.",
            )
        }
        val stateVal = runtime.state.value
        if (!stateVal.isStableState || stateVal is KodexAgentStateValue.ToolPending) {
            return ReconfigureAgentExecutionResult.Rejected(
                ReconfigureAgentExecutionRejection.AgentBusy,
                "Cannot reconfigure execution while tools or streaming operations are pending.",
            )
        }
        val storage = runtime.storage as ObservableKodexAgentStorage
        val observedNonce = storage.cacheNonce.value
        val expectedNonce = request.expectNonce?.let { raw ->
            raw.toLongOrNull() ?: return ReconfigureAgentExecutionResult.Rejected(
                ReconfigureAgentExecutionRejection.BaselineMismatch,
                "Invalid expectNonce.",
            )
        }
        if (expectedNonce != null && observedNonce != expectedNonce) {
            return ReconfigureAgentExecutionResult.Rejected(
                ReconfigureAgentExecutionRejection.BaselineMismatch,
                "Agent frontier changed before reconfiguration.",
            )
        }
        val latest = storage.latestIndex()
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
        val record = repository.getAgentRecord(agentId) ?: throw AgentNotFound()
        val targetEnvId = request.targetEnvironmentId.trim()
        if (record.parentAgentId != null && targetEnvId != currentSettings.environmentId) {
            return ReconfigureAgentExecutionResult.Rejected(
                ReconfigureAgentExecutionRejection.ChildEnvironmentChangeForbidden,
                "Subagents cannot change their bound execution environment.",
            )
        }

        // Atomically validate target directory on target environment.
        val resolvedCwd = when (
            val dirResult = persistence?.validateEnvironmentDirectory(
                targetEnvId,
                DirectoryQuery(
                    path = request.targetCwd,
                    launchBaseDirectory = if (targetEnvId == currentSettings.environmentId) currentSettings.cwd else "",
                    environmentId = targetEnvId,
                ),
            )
        ) {
            is DirectoryValidationResult.Directory -> dirResult.path
            is DirectoryValidationResult.Failure -> return ReconfigureAgentExecutionResult.Rejected(
                dirResult.reason.toReconfigureRejection(),
                "Working directory '${request.targetCwd}' is invalid on '$targetEnvId': ${dirResult.reason}.",
            )
            null -> {
                if (persistence != null) {
                    return ReconfigureAgentExecutionResult.Rejected(
                        ReconfigureAgentExecutionRejection.EnvironmentOffline,
                        "Environment '$targetEnvId' is offline.",
                    )
                }
                request.targetCwd.trim()
            }
        }

        // Validate target runner availability and environment consistency.
        val targetRunner = when (val requested = request.targetRunner) {
            is AgentRunnerSettings.Responses -> requested
            is AgentRunnerSettings.Acp -> when (
                val binding = persistence?.acpClientConfigService.resolveBinding(requested.clientConfigId, targetEnvId)
            ) {
                is AcpClientBinding.Valid -> requested.copy(configOverrides = binding.config.defaults + requested.configOverrides)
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
        val targetLlmExecution = when (targetRunner) {
            is AgentRunnerSettings.Responses -> {
                val resolved = providerStore?.resolveLlmExecutionTarget(targetRunner.providerId)
                if (providerStore != null && resolved == null) {
                    return ReconfigureAgentExecutionResult.Rejected(
                        ReconfigureAgentExecutionRejection.ProviderUnavailable,
                        "Target LLM provider '${targetRunner.providerId ?: "default"}' is unavailable.",
                    )
                }
                resolved
            }

            is AgentRunnerSettings.Acp -> null
        }

        val currentRunner = currentSettings.runner
        val activeWindow = storage.activeMessageWindowAt(latest)
        val sameWorkspace = targetEnvId == currentSettings.environmentId && resolvedCwd == currentSettings.cwd
        val sameResponsesProvider = currentRunner is AgentRunnerSettings.Responses &&
            targetRunner is AgentRunnerSettings.Responses &&
            currentRunner.providerId == targetRunner.providerId
        val sameAcpClient = currentRunner is AgentRunnerSettings.Acp &&
            targetRunner is AgentRunnerSettings.Acp &&
            currentRunner.clientConfigId == targetRunner.clientConfigId

        val isNoOp = sameWorkspace && currentRunner == targetRunner
        if (isNoOp) {
            return ReconfigureAgentExecutionResult.Updated(
                commitIndex = latest,
                workspace = AgentWorkspaceSnapshot(currentSettings.environmentId, currentSettings.cwd),
                runner = currentRunner,
                compacted = false,
            )
        }

        // 5-tier compatibility ladder:
        // Tier 1: empty conversation history -> direct switch, no compaction.
        // Tier 2: same Responses provider + same (env, cwd) -> preserve thread/turn/window, no compaction.
        //         same ACP client + same (env, cwd) -> only configOverrides changed, no compaction.
        // Tier 3/4/5: cross-provider, cross-runner, different ACP client, or workspace change with history
        //         -> generate StableSummaryCompaction checkpoint + advance window + clear upstream state.
        val needsCompaction = activeWindow.isNotEmpty() && !(sameWorkspace && (sameResponsesProvider || sameAcpClient))

        val normalizedRunner: AgentRunnerSettings = when (targetRunner) {
            is AgentRunnerSettings.Responses -> {
                if (!needsCompaction && currentRunner is AgentRunnerSettings.Responses) {
                    targetRunner.copy(
                        turnState = currentRunner.turnState,
                        previousResponseId = currentRunner.previousResponseId,
                    )
                } else {
                    targetRunner.copy(
                        turnState = null,
                        previousResponseId = null,
                    )
                }
            }

            is AgentRunnerSettings.Acp -> {
                if (!needsCompaction && currentRunner is AgentRunnerSettings.Acp && sameWorkspace && sameAcpClient) {
                    targetRunner.copy(externalSessionId = currentRunner.externalSessionId)
                } else {
                    targetRunner.copy(externalSessionId = null)
                }
            }
        }

        val checkpoint: StableSummaryCompaction? = if (needsCompaction) {
            try {
                buildReconfigureHandoffCheckpoint(
                    storage = storage,
                    latestIndex = latest,
                    currentRunner = currentRunner,
                    targetRunner = targetRunner,
                    targetLlmTarget = targetLlmExecution?.target,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                ReconfigureLogger.warn(failure) { "Failed to generate handoff summary for agent $agentId." }
                return ReconfigureAgentExecutionResult.Rejected(
                    ReconfigureAgentExecutionRejection.CompactionFailed,
                    failure.message ?: "Failed to generate handoff summary.",
                )
            }
        } else {
            null
        }

        val commitResult = runtime.reconfigureExecution(
            expectNonce = observedNonce,
            targetEnvironmentId = targetEnvId,
            targetCwd = resolvedCwd,
            targetRunner = normalizedRunner,
            advanceWindow = needsCompaction,
            checkpoint = checkpoint,
        )
        if (!commitResult.matched) {
            return ReconfigureAgentExecutionResult.Rejected(
                ReconfigureAgentExecutionRejection.BaselineMismatch,
                "Agent state changed concurrently during reconfiguration.",
            )
        }
        if (targetEnvId != currentSettings.environmentId) {
            withContext(NonCancellable) {
                runCatching {
                    persistence?.onAgentEnvironmentChanged(agentId, currentSettings.environmentId, targetEnvId)
                }
            }
        }
        return ReconfigureAgentExecutionResult.Updated(
            commitIndex = commitResult.committedIndex,
            workspace = AgentWorkspaceSnapshot(targetEnvId, resolvedCwd),
            runner = commitResult.settings.runner,
            compacted = checkpoint != null,
        )
    }

    private suspend fun RuntimeView.buildReconfigureHandoffCheckpoint(
        storage: ObservableKodexAgentStorage,
        latestIndex: Int,
        currentRunner: AgentRunnerSettings,
        targetRunner: AgentRunnerSettings,
        targetLlmTarget: io.github.stream29.kodex.openai.ProviderTarget?,
    ): StableSummaryCompaction {
        val retainedItems = storage.buildCompactionRetainedItems(latestIndex)
        val envNames = persistence?.getEnvironments()?.associate { it.environmentId.value to it.displayName }.orEmpty()

        val summary: String = when (targetRunner) {
            is AgentRunnerSettings.Responses -> {
                val commits = readPlaintextCommitsForHandoff(storage, latestIndex)
                val openAi = client
                if (openAi != null && commits.isNotEmpty()) {
                    val historyInput = projectPlaintextHistoryForCompaction(commits, envNames)
                    if (historyInput.isNotEmpty()) {
                        requestLocalCompactionSummary(
                            client = openAi,
                            target = targetLlmTarget,
                            model = targetRunner.model,
                            historyInput = historyInput,
                        )
                    } else {
                        buildDeterministicPlaintextSummary(commits)
                    }
                } else {
                    buildDeterministicPlaintextSummary(commits)
                }
            }

            is AgentRunnerSettings.Acp -> {
                if (currentRunner is AgentRunnerSettings.Acp) {
                    runtime.produceAcpHandoffSummary(latestIndex)
                        ?: buildDeterministicPlaintextSummary(readPlaintextCommitsForHandoff(storage, latestIndex))
                } else {
                    val commits = readPlaintextCommitsForHandoff(storage, latestIndex)
                    val sourceResponses = currentRunner as? AgentRunnerSettings.Responses
                    val sourceExec = sourceResponses?.let { providerStore?.resolveLlmExecutionTarget(it.providerId) }
                    val openAi = client
                    val llmSummary = if (openAi != null && sourceExec != null && commits.isNotEmpty()) {
                        runCatching {
                            val historyInput = projectPlaintextHistoryForCompaction(commits, envNames)
                            if (historyInput.isNotEmpty()) {
                                requestLocalCompactionSummary(
                                    client = openAi,
                                    target = sourceExec.target,
                                    model = sourceResponses.model,
                                    historyInput = historyInput,
                                )
                            } else {
                                null
                            }
                        }.onFailure { failure ->
                            if (failure is CancellationException) throw failure
                            ReconfigureLogger.warn(failure) {
                                "Source Responses summary failed while switching to ACP; falling back to deterministic summary."
                            }
                        }.getOrNull()
                    } else {
                        null
                    }
                    llmSummary ?: buildDeterministicPlaintextSummary(commits)
                }
            }
        }
        return StableSummaryCompaction(
            summary = summary,
            retainedItems = retainedItems,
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
        if (activeLocalSession(agentId) == null && hasSharedTurnStore) {
            checkAdmission()
            if (expectedInvocationId != null) throw AgentNotActive()
            requireIncompleteAgent(agentId)
            if (content.isEmpty()) return
            persistence?.readAgentFrontier(agentId)?.let { frontier ->
                require(frontier.latestIndex >= 0) { "Steer updates require an existing state index." }
            }
            eventBus.submitUserMessage(agentId, content)
            return
        }
        command(agentId) {
            if (content.isEmpty()) return@command
            if (expectedInvocationId != null && runtime.invocationId != expectedInvocationId) {
                throw AgentNotActive()
            }
            newWorkAdmission.withLock {
                requireIncompleteAgent(agentId)
                eventBus.submitUserMessage(session, content)
            }
        }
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

    override suspend fun resume(agentId: AgentId): Unit = command(agentId) {
        requireIncompleteAgent(agentId)
        exclusive {
            var reported = false
            try {
                resumeBeforeCompletion(agentId, onFailureReported = { reported = true })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (rejected: ConcurrentAgentRuntimeResumeException) {
                throw rejected
            } catch (completed: AgentCompleted) {
                throw completed
            } catch (missing: AgentNotFound) {
                throw missing
            } catch (failure: Throwable) {
                if (reported) {
                    throw AgentRunFailureReported(failure.message).also { it.addSuppressed(failure) }
                }
                throw failure
            }
        }
    }

    override suspend fun forcedCompact(agentId: AgentId): Int {
        if (hasSharedTurnStore && activeLocalSession(agentId) == null) {
            requireExistingAgent(agentId)
            if (effectiveTurnStore.getTurnState(agentId) != null) throw ConcurrentAgentRuntimeResumeException()
            repository.openAgent(agentId) ?: throw AgentNotFound()
        }
        return command(agentId) {
            exclusive { runtime.forcedCompact() }
        }
    }

    override suspend fun requestResume(agentId: AgentId): Boolean {
        if (activeLocalSession(agentId) == null) {
            checkAdmission()
            requireIncompleteAgent(agentId)
            if (effectiveTurnStore.getTurnState(agentId) != null) return false
            repository.openAgent(agentId) ?: throw AgentNotFound()
        }
        val accepted = CompletableDeferred<Boolean>()
        val run = startCommand(agentId, CoroutineStart.DEFAULT) {
            val completed = tryExclusive {
                resumeBeforeCompletion(agentId, onAccepted = { accepted.complete(true) })
                true
            }
            if (completed == null) {
                requireIncompleteAgent(agentId)
                accepted.complete(false)
            }
        }
        run.invokeOnCompletion { failure ->
            when (failure) {
                is ConcurrentAgentRuntimeResumeException, is AgentResumeNotAdmittedException -> accepted.complete(false)
                null -> if (!accepted.isCompleted) accepted.complete(false) else Unit
                else -> accepted.completeExceptionally(failure)
            }
        }
        return accepted.await()
    }

    private suspend fun RuntimeView.resumeBeforeCompletion(
        agentId: AgentId,
        onAccepted: (() -> Unit)? = null,
        onFailureReported: () -> Unit = {},
    ) {
        newWorkAdmission.lock()
        var locked = true
        fun release() {
            locked = false
            newWorkAdmission.unlock()
        }
        try {
            val record = requireIncompleteAgent(agentId)
            if (record.parentAgentId == null && onAccepted == null) {
                release()
                runtime.resumeWithFailureObservation(onAccepted = null, onFailureReported = onFailureReported)
            } else {
                runtime.resumeWithFailureObservation(onFailureReported = onFailureReported, onAccepted = {
                    release()
                    onAccepted?.invoke()
                })
            }
        } finally {
            if (locked) release()
        }
    }

    override suspend fun clearPending(agentId: AgentId): Int {
        if (activeLocalSession(agentId) == null) {
            requireExistingAgent(agentId)
            if (effectiveTurnStore.getTurnState(agentId) != null) {
                throw AgentTurnBusy("Cannot clear pending tool calls while a Turn is active.")
            }
            repository.openAgent(agentId) ?: throw AgentNotFound()
        }
        return command(agentId) {
            if (effectiveTurnStore.getTurnState(agentId) != null) {
                throw AgentTurnBusy("Cannot clear pending tool calls while a Turn is active.")
            }
            var committed = false
            try {
                runtime.clearPending { committed = true }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (committed) throw AgentPendingClearPartiallyCommitted(failure)
                throw failure
            }
        }
    }

    override suspend fun revertHistory(
        agentId: AgentId,
        untilExclusive: Int,
        expectedCacheNonce: Long,
    ) {
        if (activeLocalSession(agentId) == null) {
            requireExistingAgent(agentId)
            if (effectiveTurnStore.getTurnState(agentId) != null) throw AgentTurnBusy("Cannot replace running Agent history.")
            repository.openAgent(agentId) ?: throw AgentNotFound()
        }
        command(agentId) {
            exclusive {
                if (runtime.runningTurn.value != null || effectiveTurnStore.getTurnState(agentId) != null) {
                    throw AgentTurnBusy("Cannot replace running Agent history.")
                }
                runtime.modify { storage ->
                    if (runtime.runningTurn.value != null || effectiveTurnStore.getTurnState(agentId) != null) {
                        throw AgentTurnBusy("Cannot replace running Agent history.")
                    }
                    val observable = runtime.storage as ObservableKodexAgentStorage
                    if (observable.cacheNonce.value != expectedCacheNonce) throw CacheNonceMismatch()
                    val latest = storage.latestIndex()
                    if (latest >= 0 && storage.getSettingsAt(latest).runner is AgentRunnerSettings.Acp) {
                        throw AgentHistoryBoundaryInvalid("History revert is not supported for ACP sessions.")
                    }
                    if (untilExclusive <= 0 || untilExclusive.toLong() > latest.toLong() + 1L) {
                        throw AgentHistoryBoundaryInvalid("History boundary must retain initialization and lie within storage.")
                    }
                    try {
                        storage.revertIfAt(expectedCacheNonce, untilExclusive)
                    } catch (_: StorageFrontierMismatchException) {
                        throw CacheNonceMismatch()
                    }
                }
                runCatching { effectiveTurnStore.pruneControls(agentId, expectedCacheNonce) }
            }
        }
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
        currentCoroutineContext().ensureActive()
        val local = activeLocalSession(agentId)
        val capturedJob = local?.runtime?.runningTurn?.value
        if (capturedJob != null) {
            val capturedTurnId = local.runtime.acquiredTurnId(capturedJob)
            command(agentId) {
                if (capturedTurnId != null) {
                    effectiveTurnStore.signalCancel(agentId, expectedTurnId = capturedTurnId)
                }
                capturedJob.cancel()
            }
            return
        }
        val currentLease = effectiveTurnStore.getTurnState(agentId)
        if (local == null && repository.getAgentRecord(agentId) == null) throw AgentNotFound()
        if (currentLease != null) {
            effectiveTurnStore.signalCancel(agentId, expectedTurnId = currentLease.turnId)
        }
    }
}

private fun DirectoryQueryFailure.toReconfigureRejection(): ReconfigureAgentExecutionRejection = when (this) {
    DirectoryQueryFailure.UnknownEnvironment -> ReconfigureAgentExecutionRejection.UnknownEnvironment
    DirectoryQueryFailure.EnvironmentOffline -> ReconfigureAgentExecutionRejection.EnvironmentOffline
    DirectoryQueryFailure.EnvironmentRevoked -> ReconfigureAgentExecutionRejection.EnvironmentRevoked
    DirectoryQueryFailure.NotDirectory -> ReconfigureAgentExecutionRejection.NotDirectory
    DirectoryQueryFailure.InvalidPath -> ReconfigureAgentExecutionRejection.InvalidPath
    else -> ReconfigureAgentExecutionRejection.DirectoryUnavailable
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
private val ReconfigureLogger = KotlinLogging.logger("AgentReconfigure")

private class RuntimeView(
    agentId: AgentId,
    val session: KodexAgentSession,
    activeTextSinkProvider: () -> ActiveTextSink?,
) {
    val operations: CoroutineScope = session.supervisorChildScope()
    val runtime: AgentRuntime get() = session.runtime
    val newWorkAdmission = Mutex()
    private val admission = Mutex()
    val streams = RuntimeStreams(session, operations, agentId, activeTextSinkProvider)

    suspend fun <T> exclusive(block: suspend () -> T): T {
        if (!admission.tryLock()) throw AgentTurnBusy("This Agent already has a running or history operation.")
        try {
            return block()
        } finally {
            admission.unlock()
        }
    }

    suspend fun <T : Any> tryExclusive(block: suspend () -> T): T? {
        if (!admission.tryLock()) return null
        try {
            return block()
        } finally {
            admission.unlock()
        }
    }
}
