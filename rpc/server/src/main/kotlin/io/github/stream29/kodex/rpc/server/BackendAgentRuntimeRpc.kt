@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.rpc.server

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agenteventbus.AgentEventBus
import io.github.stream29.kodex.agentruntime.contract.AgentRuntime
import io.github.stream29.kodex.agentruntime.contract.ConcurrentAgentRuntimeResumeException
import io.github.stream29.kodex.agentruntime.contract.AgentResumeNotAdmittedException
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentstate.contract.KodexAgentStateValue
import io.github.stream29.kodex.agentstate.contract.clearPending
import io.github.stream29.kodex.agentstate.contract.forcedCompact
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.ObservableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.StorageFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.openai.SearchResponse
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.getOrThrow
import io.github.stream29.kodex.env.protocol.BuiltInLocalEnvironmentIdValue
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.contract.AgentRuntimeRpc
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.rpc.models.GeneratedImagePayload
import io.github.stream29.kodex.rpc.models.ImageGenToolArguments
import io.github.stream29.kodex.rpc.models.Notification
import io.github.stream29.kodex.rpc.models.ShellSessionState
import io.github.stream29.kodex.rpc.models.SubagentSpawnRejection
import io.github.stream29.kodex.rpc.models.SubagentSpawnRequest
import io.github.stream29.kodex.rpc.models.SubagentSpawnResult
import io.github.stream29.kodex.tool.imagegeneration.ImageGenerationToolClient
import io.github.stream29.kodex.tool.imagegeneration.imageArtifactDirectory
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecProcessSession
import io.github.stream29.kodex.tool.webrun.WebRunToolClient
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.github.stream29.kodex.utils.rpcexception.AgentRunFailureReported
import io.github.stream29.kodex.agentstorage.contract.ext.AskUserAlreadyAnswered
import io.github.stream29.kodex.agentstorage.contract.ext.AskUserEntryNotFound
import io.github.stream29.kodex.utils.rpcexception.AskAnswerRejected
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import io.github.stream29.kodex.utils.rpcexception.NoMatchException
import io.github.stream29.kodex.utils.rpcexception.AgentNotActive
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.AgentCompleted
import io.github.stream29.kodex.utils.rpcexception.ShellSessionNotRegistered
import io.github.stream29.kodex.utils.rpcexception.SubagentCompletionNoticeFailed
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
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
import kotlinx.io.files.Path
import kotlin.uuid.Uuid

internal class BackendAgentRuntimeRpc(
    private val repository: KodexSessionRepository,
    private val eventBus: AgentEventBus,
    private val client: OpenAiClient? = null,
    private val home: Path? = null,
    private val checkAdmission: () -> Unit = {},
    private val subagentSpawner: BackendSubagentSpawner? = null,
    private val archiveSession: suspend (AgentId) -> Unit = { repository.getEntry(it).archive() },
    private val markChildCompleted: suspend (AgentId) -> AgentId? = { error("Subagent persistence is not configured.") },
    turnStore: TurnStore? = null,
    private val persistence: BackendPersistence? = null,
    private val onNotification: (Notification) -> Unit = {},
) : AgentRuntimeRpc {
    private val effectiveTurnStore: TurnStore = turnStore ?: repository.turnStore
    private val hasSharedTurnStore: Boolean = turnStore != null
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
                RuntimeView(session).also { created ->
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

    override suspend fun compareAndSetSettings(
        agentId: AgentId,
        expect: KodexAgentSettings,
        update: KodexAgentSettings,
    ): Boolean =
        command(agentId) {
            val validatedUpdate = if (update.cwd != expect.cwd) {
                val envId = repository.getSessionEnvironmentId(agentId)
                    ?.trim()
                    ?.takeIf(String::isNotEmpty)
                    ?: BuiltInLocalEnvironmentIdValue
                val resolvedCwd = if (envId == BuiltInLocalEnvironmentIdValue) {
                    resolveSpawnDirectory(update.cwd, mustBeAbsolute = false)
                        ?: throw IllegalArgumentException("Invalid working directory '${update.cwd}' on environment '$envId'.")
                } else {
                    val activePersistence = persistence
                        ?: throw IllegalArgumentException("Environment '$envId' directory validation is unavailable.")
                    if (activePersistence.getEnvironments().any {
                            it.environmentId.value == envId && it.status == EnvironmentStatus.Revoked
                        }
                    ) {
                        throw IllegalArgumentException("Environment '$envId' is revoked.")
                    }
                    when (
                        val result = activePersistence.validateEnvironmentDirectory(
                            envId,
                            DirectoryQuery(path = update.cwd, launchBaseDirectory = "", environmentId = envId),
                        )
                    ) {
                        is DirectoryValidationResult.Directory -> result.path
                        is DirectoryValidationResult.Failure ->
                            throw IllegalArgumentException(
                                "Invalid working directory '${update.cwd}' on environment '$envId': ${result.reason}",
                            )
                        null ->
                            throw IllegalArgumentException(
                                "Environment '$envId' is unavailable or cannot validate working directory '${update.cwd}'.",
                            )
                    }
                }
                update.copy(cwd = resolvedCwd)
            } else {
                update
            }
            runtime.compareAndSetSettings(expect, validatedUpdate)
        }

    override suspend fun getState(agentId: AgentId): AgentStateValue =
        view(agentId).streams.getState()

    override fun getStateFlow(agentId: AgentId): Flow<AgentStateValue> = flow {
        val view = view(agentId)
        emitAll(view.session.observeActive(checkAdmission, view.streams.stateFlow()))
    }

    override fun currentFlow(agentId: AgentId, nonce: Long): Flow<ResponsesStreamEvent> = flow {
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
    ): AskUserEntry =
        command(agentId) {
            val currentSettings = runtime.storage.getSettingsAt(runtime.storage.latestIndex())
            check(currentSettings.requestUserInputMode == RequestUserInputMode.AskUser) {
                "Asking the user is disabled when RequestUserInputMode is NoQuestion."
            }
            val entry = runtime.createAskUser(arguments)
            onNotification(Notification.AskUserCreated(session.rootAgentId, entry, agentId))
            entry
        }

    override suspend fun runWebSearch(
        agentId: AgentId,
        commands: SearchCommands,
    ): SearchResponse =
        command(agentId) {
            val openAi = checkNotNull(client) { "OpenAiClient is not configured on BackendAgentRuntimeRpc." }
            val currentSettings = runtime.storage.getSettingsAt(runtime.storage.latestIndex())
            WebRunToolClient(
                client = openAi,
                sessionId = currentSettings.threadId.ifEmpty { currentSettings.firstWindowId.ifEmpty { "agent:${session.rootAgentId}" } },
                modelProvider = { currentSettings.model },
            ).run(commands).getOrThrow().copy(encryptedOutput = null)
        }

    override suspend fun generateImage(
        agentId: AgentId,
        arguments: ImageGenToolArguments,
    ): GeneratedImagePayload =
        command(agentId) {
            val openAi = checkNotNull(client) { "OpenAiClient is not configured on BackendAgentRuntimeRpc." }
            ImageGenerationToolClient(client = openAi).generatePayload(arguments)
        }

    override suspend fun resume(agentId: AgentId): Unit = command(agentId) {
        requireIncompleteAgent(agentId)
        exclusive {
            val before = runtime.latestIndex.value
            val acceptedState = runtime.isAcceptedResumeStart(before)
            try {
                resumeBeforeCompletion(agentId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (rejected: ConcurrentAgentRuntimeResumeException) {
                throw rejected
            } catch (completed: AgentCompleted) {
                throw completed
            } catch (missing: AgentNotFound) {
                throw missing
            } catch (failure: Throwable) {
                if (acceptedState) {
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
                resumeBeforeCompletion(agentId) { accepted.complete(true) }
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

    private suspend fun RuntimeView.resumeBeforeCompletion(agentId: AgentId, onAccepted: (() -> Unit)? = null) {
        newWorkAdmission.lock()
        var locked = true
        fun release() {
            locked = false
            newWorkAdmission.unlock()
        }
        try {
            val record = requireIncompleteAgent(agentId)
            if (record.parentAgentId == null && onAccepted == null) {
                // The synchronous root operation retains its existing no-op behavior on an empty history.
                release()
                runtime.resume()
            } else {
                runtime.resume {
                    // Completion need not wait for the accepted model turn or stop it.
                    release()
                    onAccepted?.invoke()
                }
            }
        } finally {
            if (locked) release()
        }
    }

    override suspend fun clearPending(agentId: AgentId): Int {
        if (activeLocalSession(agentId) == null) {
            requireExistingAgent(agentId)
            require(effectiveTurnStore.getTurnState(agentId) == null) {
                "Cannot clear pending tool calls while a Turn is active."
            }
            repository.openAgent(agentId) ?: throw AgentNotFound()
        }
        return command(agentId) {
            require(effectiveTurnStore.getTurnState(agentId) == null) {
                "Cannot clear pending tool calls while a Turn is active."
            }
            runtime.clearPending()
        }
    }

    override suspend fun revertHistory(
        agentId: AgentId,
        untilExclusive: Int,
        expectedCacheNonce: Long,
    ) {
        if (activeLocalSession(agentId) == null) {
            requireExistingAgent(agentId)
            require(effectiveTurnStore.getTurnState(agentId) == null) { "Cannot replace running Agent history." }
            repository.openAgent(agentId) ?: throw AgentNotFound()
        }
        command(agentId) {
            exclusive {
                require(runtime.runningTurn.value == null && effectiveTurnStore.getTurnState(agentId) == null) {
                    "Cannot replace running Agent history."
                }
                runtime.modify { storage ->
                    require(runtime.runningTurn.value == null && effectiveTurnStore.getTurnState(agentId) == null) {
                        "Cannot replace running Agent history."
                    }
                    val observable = runtime.storage as ObservableKodexAgentStorage
                    if (observable.cacheNonce.value != expectedCacheNonce) throw CacheNonceMismatch()
                    require(untilExclusive > 0 && untilExclusive <= storage.latestIndex() + 1) {
                        "History boundary must retain initialization and lie within storage."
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

    override suspend fun getShellSessions(agentId: AgentId): Map<Int, ShellSessionState> =
        view(agentId).streams.getShells()

    override fun getShellSessionsFlow(agentId: AgentId): Flow<Map<Int, ShellSessionState>> = flow {
        val view = view(agentId)
        emitAll(view.session.observeActive(checkAdmission, view.streams.shellsFlow()))
    }

    override suspend fun readShellSessionOutput(
        agentId: AgentId,
        shellSessionId: Int,
        offset: ULong,
        limit: UInt,
        expectedRegistrationNonce: String?,
    ): StdoutSlice {
        currentCoroutineContext().ensureActive()
        val session = openSession(agentId)
        val shell = session.runtime.unifiedExecToolClient.activeSessions.value
            .registeredShell(shellSessionId, expectedRegistrationNonce)
        val output = shell.readOutput(offset = offset, limit = limit)
        currentCoroutineContext().ensureActive()
        if (repository.openSessions.value[agentId] !== session || !session.coroutineContext.job.isActive) {
            throw AgentNotActive()
        }
        return output
    }

    override suspend fun writeShellSessionStdin(
        agentId: AgentId,
        shellSessionId: Int,
        chars: String,
        closeInput: Boolean,
    ): Unit =
        command(agentId) {
            val shellSession = requireNotNull(runtime.unifiedExecToolClient.activeSessions.value[shellSessionId]) {
                "Shell session is no longer registered."
            }
            shellSession.writeStdin(chars = chars, closeInput = closeInput)
        }

    override suspend fun closeShellSession(
        agentId: AgentId,
        shellSessionId: Int,
        expectedRegistrationNonce: String?,
    ): Unit =
        command(agentId) {
            runtime.unifiedExecToolClient.activeSessions.value
                .registeredShell(shellSessionId, expectedRegistrationNonce).close()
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
        val currentLease = effectiveTurnStore.getTurnState(agentId)
        if (activeLocalSession(agentId) == null) {
            if (repository.getAgentRecord(agentId) == null) throw AgentNotFound()
            if (currentLease != null) {
                effectiveTurnStore.signalCancel(agentId, expectedTurnId = currentLease.turnId)
            }
            return
        }
        command(agentId) {
            val capturedLocalJob = runtime.runningTurn.value
            val activeLease = effectiveTurnStore.getTurnState(agentId)
            if (activeLease != null) {
                effectiveTurnStore.signalCancel(agentId, expectedTurnId = activeLease.turnId)
                if (capturedLocalJob != null && runtime.runningTurn.value === capturedLocalJob) {
                    capturedLocalJob.cancel()
                }
            } else if (capturedLocalJob != null && runtime.runningTurn.value === capturedLocalJob) {
                capturedLocalJob.cancel()
            }
        }
    }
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

internal fun Map<Int, UnifiedExecProcessSession>.registeredShell(
    id: Int,
    expectedRegistrationNonce: String?,
): UnifiedExecProcessSession {
    val shell = this[id] ?: throw ShellSessionNotRegistered()
    if (expectedRegistrationNonce != null && expectedRegistrationNonce != shell.registrationNonce) {
        throw ShellSessionNotRegistered()
    }
    return shell
}

private val CompletionLogger = KotlinLogging.logger("SubagentCompletion")

private class RuntimeView(val session: KodexAgentSession) {
    val operations: CoroutineScope = session.supervisorChildScope()
    val runtime: AgentRuntime get() = session.runtime
    val newWorkAdmission = Mutex()
    private val admission = Mutex()
    val streams = RuntimeStreams(session, operations)

    suspend fun <T> exclusive(block: suspend () -> T): T {
        check(admission.tryLock()) { "This Agent already has a running or history operation." }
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

private suspend fun AgentRuntime.isAcceptedResumeStart(beforeIndex: Int): Boolean =
    when (state.value) {
        KodexAgentStateValue.Empty -> beforeIndex >= 0 && getPendingSteer().isNotEmpty()
        KodexAgentStateValue.ExternalWrite,
        KodexAgentStateValue.Compacting,
        is KodexAgentStateValue.RequestResponse,
        -> false

        else -> true
    }
