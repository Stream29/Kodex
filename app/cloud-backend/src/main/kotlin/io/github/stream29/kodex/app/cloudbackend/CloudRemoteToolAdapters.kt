@file:OptIn(ExperimentalCoroutinesApi::class, kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentcontext.contract.RemoteContextDocument
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentstate.contract.KodexAgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatchToolExecutionResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMediaResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTextTool
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingFunctionToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPatch
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.DefaultSessionEnvironmentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.SessionCatalogViewTable
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.innerJoin
import org.jetbrains.exposed.v1.jdbc.select
import io.github.stream29.kodex.env.protocol.DiscoveredContextFile
import io.github.stream29.kodex.env.protocol.BuiltInLocalEnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.NotDispatchedReason
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.openai.ResponsesApiTool
import io.github.stream29.kodex.openai.ToolSpec
import io.github.stream29.kodex.rpc.models.BackendChildDirectory
import io.github.stream29.kodex.rpc.models.DirectoryListResult
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.tool.applypatch.ApplyPatchTools
import io.github.stream29.kodex.tool.contract.Tool
import io.github.stream29.kodex.tool.contract.typedTool
import io.github.stream29.kodex.tool.plan.updatePlanTool
import io.github.stream29.kodex.tool.readmedia.MediaDetail
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolOutput
import io.github.stream29.kodex.tool.readmedia.ReadMediaTools
import io.github.stream29.kodex.tool.unifiedexec.ExecCommandArguments
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecClient
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecCompletedSessionRetentionMillis
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecMaximumYieldTimeMillis
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecMinimumYieldTimeMillis
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecOutput
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecProcessSession
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecToolException
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecTools
import io.github.stream29.kodex.utils.applypatch.AddFileHunk
import io.github.stream29.kodex.utils.applypatch.DeleteFileHunk
import io.github.stream29.kodex.utils.applypatch.Patch
import io.github.stream29.kodex.utils.applypatch.PatchAffectedPaths
import io.github.stream29.kodex.utils.applypatch.PatchApplyResult
import io.github.stream29.kodex.utils.applypatch.UpdateFileHunk
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.github.stream29.kodex.utils.images.PromptImageMode
import io.github.stream29.kodex.utils.images.PromptImages
import io.github.stream29.kodex.utils.images.codec.HostPromptImageTransformer
import io.github.stream29.kodex.utils.images.toPromptImage
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.encoding.Base64
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

internal object CloudEnvironmentBridgeRegistry {
    private val bridges = ConcurrentHashMap<KodexSessionRepository, CloudEnvironmentRuntimeBridge>()

    fun register(repository: KodexSessionRepository, bridge: CloudEnvironmentRuntimeBridge) {
        bridges[repository] = bridge
    }

    fun unregister(repository: KodexSessionRepository) {
        bridges.remove(repository)
    }

    fun get(repository: KodexSessionRepository): CloudEnvironmentRuntimeBridge? = bridges[repository]
}

private data class CachedRemoteContextEntry(
    val environmentId: String,
    val fingerprint: String,
    val content: String,
)

internal class CloudEnvironmentRuntimeBridge(
    private val database: PostgresDatabase,
    private val defaultEnvironmentId: String,
    private val dispatcher: CoroutineDispatcher = database.ioDispatcher,
    initialHub: EnvironmentConnectionHub? = null,
) {
    private val hubState: MutableStateFlow<EnvironmentConnectionHub?> = MutableStateFlow(initialHub)
    private val contextCache: ConcurrentHashMap<String, CachedRemoteContextEntry> = ConcurrentHashMap()
    private val agentEnvironmentCache: ConcurrentHashMap<AgentId, String> = ConcurrentHashMap()
    private val fallbackLocalDescriptor: EnvironmentDescriptor = buildHostLocalEnvironmentDescriptor()

    fun attachHub(hub: EnvironmentConnectionHub) {
        hubState.value = hub
    }

    fun detachHub(hub: EnvironmentConnectionHub) {
        hubState.compareAndSet(hub, null)
    }

    suspend fun getEnvironments(): List<EnvironmentDescriptor> {
        val hub = hubState.value ?: return listOf(fallbackLocalDescriptor)
        return withContext(dispatcher) { hub.refreshEnvironments() }
    }

    fun getEnvironmentsFlow(): Flow<List<EnvironmentDescriptor>> =
        hubState.flatMapLatest { hub ->
            hub?.environments ?: flowOf(listOf(fallbackLocalDescriptor))
        }.distinctUntilChanged()

    suspend fun revokeEnvironment(environmentId: EnvironmentId): Boolean {
        if (environmentId == BuiltInLocalEnvironmentId) return false
        val hub = hubState.value ?: return false
        return hub.revokeEnvironment(environmentId)
    }

    fun wrapDependencies(base: KodexAgentDependencies): KodexAgentDependencies = KodexAgentDependencies(
        client = base.client,
        modelCatalog = base.modelCatalog,
        contextSettings = base.contextSettings,
        shellSettings = base.shellSettings,
        clock = base.clock,
        turnStore = base.turnStore,
        toolSetFactory = { state, dependencies, invocationId ->
            base.toolSetFactory?.invoke(state, dependencies, invocationId)
                ?: createToolSetIfRemote(state, invocationId)
        },
        remoteContextProvider = { agentId, cwd ->
            base.remoteContextProvider?.invoke(agentId, cwd)
                ?: provideRemoteContext(agentId, cwd)
        },
    )

    private fun queryAgentEnvironmentId(agentId: AgentId): String? =
        AgentsTable
            .innerJoin(SessionCatalogViewTable, { rootAgentId }, { rootAgentId })
            .select(SessionCatalogViewTable.environmentId)
            .where { AgentsTable.agentId eq agentId.value }
            .singleOrNull()
            ?.get(SessionCatalogViewTable.environmentId)

    private fun resolveAgentEnvironmentIdCachedOrSync(agentId: AgentId): String? =
        agentEnvironmentCache[agentId]
            ?: database.transaction { queryAgentEnvironmentId(agentId) }
                ?.also { resolved -> agentEnvironmentCache[agentId] = resolved }

    private suspend fun resolveAgentEnvironmentIdSuspend(agentId: AgentId): String? =
        agentEnvironmentCache[agentId]
            ?: database.suspendTransaction(dispatcher) { queryAgentEnvironmentId(agentId) }
                ?.also { resolved -> agentEnvironmentCache[agentId] = resolved }

    fun createToolSetIfRemote(
        state: KodexAgentState,
        invocationId: String,
    ): Pair<List<Tool>, UnifiedExecClient>? {
        val agentId = state.agentId ?: return null
        val sessionEnvId = resolveAgentEnvironmentIdCachedOrSync(agentId) ?: defaultEnvironmentId
        if (sessionEnvId == DefaultSessionEnvironmentId) return null

        val targetEnvId = EnvironmentId(sessionEnvId)
        val workingDirectoryProvider: suspend () -> Path = {
            state.storage.getSettingsAt(state.storage.latestIndex()).cwd
        }
        val gatewayProvider: () -> RemoteEnvironmentExecutionGateway? = {
            hubState.value?.let { hub ->
                RemoteEnvironmentExecutionGateway(
                    hub = hub,
                    environmentId = targetEnvId,
                    agentId = agentId,
                    invocationId = invocationId,
                )
            }
        }
        val execClient = RemoteUnifiedExecClient(
            parentScope = state,
            environmentId = targetEnvId,
            agentId = agentId,
            workingDirectoryProvider = workingDirectoryProvider,
            hubFlow = hubState,
            gatewayProvider = gatewayProvider,
        )
        val tools = listOf(
            RemoteApplyPatchTool(
                environmentId = targetEnvId,
                workingDirectoryProvider = workingDirectoryProvider,
                gatewayProvider = gatewayProvider,
            ),
            createRemoteReadMediaTool(
                environmentId = targetEnvId,
                workingDirectoryProvider = workingDirectoryProvider,
                gatewayProvider = gatewayProvider,
            ),
            state.updatePlanTool(),
            UnifiedExecTools.createTool(execClient),
        )
        return tools to execClient
    }

    suspend fun provideRemoteContext(
        agentId: AgentId,
        cwd: Path,
    ): List<RemoteContextDocument>? {
        val sessionEnvId = resolveAgentEnvironmentIdSuspend(agentId) ?: defaultEnvironmentId
        if (sessionEnvId == DefaultSessionEnvironmentId) return null

        val targetEnvId = EnvironmentId(sessionEnvId)
        val hub = hubState.value ?: return emptyList()
        val gateway = RemoteEnvironmentExecutionGateway(
            hub = hub,
            environmentId = targetEnvId,
            agentId = agentId,
        )
        val knownFingerprints = buildMap {
            for ((cacheKey, entry) in contextCache.entries) {
                if (entry.environmentId == sessionEnvId) {
                    val path = cacheKey.removePrefix("$sessionEnvId:")
                    put(path, entry.fingerprint)
                }
            }
        }

        val initialResult = gateway.scanEnvironmentContext(
            EnvironmentOperation.ScanEnvironmentContext(
                workingDirectory = cwd.toString(),
                knownFingerprints = knownFingerprints,
            ),
        )
        val scanned = when (initialResult) {
            is RemoteExecutionResult.Success -> initialResult.value
            is RemoteExecutionResult.Failure -> return emptyList()
        }

        val resolved = materializeContextFiles(sessionEnvId, scanned.files)
        if (resolved != null) return resolved

        val fullRescan = gateway.scanEnvironmentContext(
            EnvironmentOperation.ScanEnvironmentContext(
                workingDirectory = cwd.toString(),
                knownFingerprints = emptyMap(),
            ),
        )
        return when (fullRescan) {
            is RemoteExecutionResult.Success -> materializeContextFiles(sessionEnvId, fullRescan.value.files).orEmpty()
            is RemoteExecutionResult.Failure -> emptyList()
        }
    }

    private fun materializeContextFiles(
        envIdValue: String,
        files: List<DiscoveredContextFile>,
    ): List<RemoteContextDocument>? {
        val docs = ArrayList<RemoteContextDocument>(files.size)
        for (file in files) {
            val cacheKey = "$envIdValue:${file.path}"
            val body = when {
                file.content != null -> {
                    contextCache[cacheKey] = CachedRemoteContextEntry(
                        environmentId = envIdValue,
                        fingerprint = file.fingerprint,
                        content = file.content!!,
                    )
                    file.content!!
                }
                file.unchanged -> {
                    val cached = contextCache[cacheKey]?.takeIf { it.fingerprint == file.fingerprint }
                        ?: return null
                    cached.content
                }
                else -> continue
            }
            docs += RemoteContextDocument(
                path = file.path,
                scope = file.scope,
                kind = file.kind,
                content = body,
            )
        }
        return docs
    }

    suspend fun validateEnvironmentDirectory(
        environmentId: String,
        query: DirectoryQuery,
    ): DirectoryValidationResult? {
        if (environmentId == DefaultSessionEnvironmentId) return null
        if (query.path.isBlank() || '\u0000' in query.path) {
            return DirectoryValidationResult.Failure(DirectoryQueryFailure.InvalidPath)
        }
        val hub = hubState.value ?: return DirectoryValidationResult.Failure(DirectoryQueryFailure.FileSystem)
        val gateway = RemoteEnvironmentExecutionGateway(hub, EnvironmentId(environmentId))
        val targetPath = resolveRemoteQueryPath(query)
        return when (val result = gateway.validateDirectory(EnvironmentOperation.ValidateDirectory(targetPath))) {
            is RemoteExecutionResult.Success -> {
                val validated = result.value
                val canonical = validated.canonicalPath
                if (validated.valid && !canonical.isNullOrBlank()) {
                    DirectoryValidationResult.Directory(canonical)
                } else {
                    DirectoryValidationResult.Failure(DirectoryQueryFailure.NotDirectory)
                }
            }
            is RemoteExecutionResult.Failure -> DirectoryValidationResult.Failure(DirectoryQueryFailure.FileSystem)
        }
    }

    suspend fun listEnvironmentDirectories(
        environmentId: String,
        query: DirectoryQuery,
    ): DirectoryListResult? {
        if (environmentId == DefaultSessionEnvironmentId) return null
        val validated = validateEnvironmentDirectory(environmentId, query) ?: return null
        val canonicalDir = when (validated) {
            is DirectoryValidationResult.Directory -> validated.path
            is DirectoryValidationResult.Failure ->
                return DirectoryListResult.Failure(validated.reason, validated.parentDirectory)
        }
        val hub = hubState.value ?: return DirectoryListResult.Failure(DirectoryQueryFailure.FileSystem)
        val gateway = RemoteEnvironmentExecutionGateway(hub, EnvironmentId(environmentId))
        return when (val result = gateway.listDirectories(EnvironmentOperation.ListDirectories(canonicalDir))) {
            is RemoteExecutionResult.Success -> {
                val listing = result.value
                val children = listing.entries.map { entryPath ->
                    val name = entryPath.trimEnd('/', '\\')
                        .substringAfterLast('/')
                        .substringAfterLast('\\')
                        .ifEmpty { entryPath }
                    BackendChildDirectory(path = entryPath, name = name)
                }.sortedWith(
                    compareBy<BackendChildDirectory> { it.name.lowercase() }.thenBy { it.path },
                )
                DirectoryListResult.Directories(
                    directory = listing.path,
                    parentDirectory = listing.parentPath,
                    children = children,
                )
            }
            is RemoteExecutionResult.Failure -> DirectoryListResult.Failure(DirectoryQueryFailure.FileSystem)
        }
    }
}

internal class RemoteUnifiedExecClient(
    parentScope: CoroutineScope,
    private val environmentId: EnvironmentId,
    private val agentId: AgentId,
    private val workingDirectoryProvider: suspend () -> Path,
    hubFlow: StateFlow<EnvironmentConnectionHub?>,
    private val gatewayProvider: () -> RemoteEnvironmentExecutionGateway?,
) : UnifiedExecClient {
    private val clientScope: CoroutineScope = parentScope.supervisorChildScope()
    private val mutableSessions: MutableStateFlow<Map<Int, RemoteUnifiedExecProcessSession>> =
        MutableStateFlow(emptyMap())

    override val activeSessions: StateFlow<Map<Int, UnifiedExecProcessSession>> =
        mutableSessions.asStateFlow()

    init {
        clientScope.launch(start = CoroutineStart.UNDISPATCHED) {
            hubFlow.collectLatest { hub ->
                hub?.terminalExitedEvents?.collect { event ->
                    if (event.environmentId == environmentId && event.agentId == agentId) {
                        mutableSessions.value[event.sessionId]?.onRemoteExited(event.exitCode)
                    }
                }
            }
        }
    }

    override suspend fun execCommand(arguments: ExecCommandArguments): UnifiedExecOutput {
        if (arguments.command.isBlank()) throw UnifiedExecToolException("`cmd` must not be blank.")
        if (arguments.yieldTimeMillis < 0) throw UnifiedExecToolException("`yield_time_ms` must not be negative.")
        if (arguments.maxOutputTokens < 0) throw UnifiedExecToolException("`max_output_tokens` must not be negative.")

        val gateway = gatewayProvider() ?: throw UnifiedExecToolException(
            offlineGatewayFailureMessage(environmentId),
        )
        val baseWorkdir = workingDirectoryProvider().toString()
        val effectiveWorkdir = resolveRemoteSubpath(baseWorkdir, arguments.workdir)
        val clampedYieldMillis = arguments.yieldTimeMillis.coerceIn(
            UnifiedExecMinimumYieldTimeMillis,
            UnifiedExecMaximumYieldTimeMillis,
        )
        val maxTokens = arguments.maxOutputTokens.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val started = TimeSource.Monotonic.markNow()

        val result = gateway.execCommand(
            EnvironmentOperation.ExecCommand(
                command = arguments.command,
                workingDirectory = effectiveWorkdir,
                shell = arguments.shell?.path?.toString(),
                login = true,
                tty = true,
                yieldTimeMillis = clampedYieldMillis,
                maxOutputTokens = maxTokens,
            ),
        )
        val wallSeconds = started.elapsedNow().inWholeNanoseconds / 1_000_000_000.0
        return when (result) {
            is RemoteExecutionResult.Failure -> throw UnifiedExecToolException(result.agentFacingMessage)
            is RemoteExecutionResult.Success -> {
                val shellOutput = result.value
                val byteCount = if (shellOutput.totalBytes > 0uL) {
                    shellOutput.totalBytes.coerceAtMost(Long.MAX_VALUE.toULong()).toLong()
                } else {
                    shellOutput.output.encodeToByteArray().size.toLong()
                }
                val approxTokens = (byteCount + 3L) / 4L
                if (shellOutput.running && shellOutput.sessionId != null) {
                    val sessionId = shellOutput.sessionId!!
                    val nonce = shellOutput.registrationNonce ?: Uuid.random().toString()
                    val remoteSession = RemoteUnifiedExecProcessSession(
                        ownerScope = clientScope,
                        environmentId = environmentId,
                        sessionId = sessionId,
                        registrationNonce = nonce,
                        cwd = Path(effectiveWorkdir),
                        arguments = arguments,
                        gatewayProvider = gatewayProvider,
                        onEvict = ::evictIfSame,
                    )
                    mutableSessions.update { current -> current + (sessionId to remoteSession) }
                    UnifiedExecOutput(
                        chunkId = nextRemoteChunkId(),
                        wallTimeSeconds = wallSeconds,
                        exitCode = null,
                        sessionId = sessionId,
                        originalTokenCount = approxTokens,
                        output = shellOutput.output,
                    )
                } else {
                    UnifiedExecOutput(
                        chunkId = nextRemoteChunkId(),
                        wallTimeSeconds = wallSeconds,
                        exitCode = shellOutput.exitCode ?: 0,
                        sessionId = null,
                        originalTokenCount = approxTokens,
                        output = shellOutput.output,
                    )
                }
            }
        }
    }

    private fun evictIfSame(session: RemoteUnifiedExecProcessSession) {
        mutableSessions.update { current ->
            if (current[session.sessionId] === session) current - session.sessionId else current
        }
    }

    override fun close() {
        val snapshot = mutableSessions.value.values.toList()
        mutableSessions.value = emptyMap()
        snapshot.forEach { it.cancelRetention() }
        clientScope.cancel()
    }
}

internal class RemoteUnifiedExecProcessSession(
    private val ownerScope: CoroutineScope,
    private val environmentId: EnvironmentId,
    override val sessionId: Int,
    override val registrationNonce: String,
    override val cwd: Path,
    override val arguments: ExecCommandArguments,
    private val gatewayProvider: () -> RemoteEnvironmentExecutionGateway?,
    private val onEvict: (RemoteUnifiedExecProcessSession) -> Unit,
) : UnifiedExecProcessSession {
    private val mutableExitCode: MutableStateFlow<Int?> = MutableStateFlow(null)
    override val exitCode: StateFlow<Int?> = mutableExitCode.asStateFlow()

    @Volatile
    private var retentionJob: Job? = null

    fun onRemoteExited(code: Int) {
        if (mutableExitCode.compareAndSet(null, code)) {
            scheduleRetentionEviction()
        }
    }

    private fun scheduleRetentionEviction() {
        if (retentionJob != null) return
        retentionJob = ownerScope.launch {
            delay(UnifiedExecCompletedSessionRetentionMillis.milliseconds)
            onEvict(this@RemoteUnifiedExecProcessSession)
        }
    }

    fun cancelRetention() {
        retentionJob?.cancel()
    }

    override suspend fun readOutput(offset: ULong, limit: UInt): StdoutSlice {
        val gateway = gatewayProvider() ?: throw UnifiedExecToolException(
            offlineGatewayFailureMessage(environmentId),
        )
        val result = gateway.readShellOutput(
            EnvironmentOperation.ReadShellOutput(
                sessionId = sessionId,
                offset = offset,
                limit = limit,
                registrationNonce = registrationNonce,
            ),
        )
        return when (result) {
            is RemoteExecutionResult.Failure -> throw UnifiedExecToolException(result.agentFacingMessage)
            is RemoteExecutionResult.Success -> {
                val out = result.value
                if (!out.running && out.exitCode != null) {
                    onRemoteExited(out.exitCode!!)
                }
                val bytes = out.output.encodeToByteArray()
                val total = maxOf(out.totalBytes, offset + bytes.size.toULong())
                val effectiveOffset = minOf(offset, total)
                val nextOffset = minOf(total, effectiveOffset + bytes.size.toULong())
                StdoutSlice(
                    head = bytes,
                    tail = byteArrayOf(),
                    omittedByteCount = 0uL,
                    offset = effectiveOffset,
                    nextOffset = nextOffset,
                    totalByteCount = total,
                )
            }
        }
    }

    override suspend fun writeStdin(chars: String, closeInput: Boolean) {
        val gateway = gatewayProvider() ?: throw UnifiedExecToolException(
            offlineGatewayFailureMessage(environmentId),
        )
        val result = gateway.writeStdin(
            EnvironmentOperation.WriteStdin(
                sessionId = sessionId,
                chars = chars,
                yieldTimeMillis = 0L,
                closeInput = closeInput,
            ),
        )
        when (result) {
            is RemoteExecutionResult.Failure -> throw UnifiedExecToolException(result.agentFacingMessage)
            is RemoteExecutionResult.Success -> {
                val out = result.value
                if (!out.running && out.exitCode != null) {
                    onRemoteExited(out.exitCode!!)
                }
            }
        }
    }

    override fun close() {
        val gateway = gatewayProvider()
        if (gateway != null) {
            ownerScope.launch {
                val closed = runCatching {
                    gateway.closeShellSession(
                        EnvironmentOperation.CloseShellSession(
                            sessionId = sessionId,
                            registrationNonce = registrationNonce,
                        ),
                    )
                }.getOrNull()
                val exit = (closed as? RemoteExecutionResult.Success)?.value?.exitCode ?: -1
                onRemoteExited(exit)
            }
        } else {
            onRemoteExited(-1)
        }
    }
}

internal class RemoteApplyPatchTool(
    private val environmentId: EnvironmentId,
    private val workingDirectoryProvider: suspend () -> Path,
    private val gatewayProvider: () -> RemoteEnvironmentExecutionGateway?,
) : Tool {
    override val spec: ToolSpec = ApplyPatchTools.spec

    override fun close(): Unit = Unit

    override suspend fun handle(pending: PendingToolCall): AgentCommit.CompletedTool {
        currentCoroutineContext().ensureActive()
        return when (pending) {
            is PendingFunctionToolCall -> StableTextTool(
                callId = pending.callId,
                itemId = pending.itemId,
                name = pending.name,
                namespace = pending.namespace,
                arguments = pending.arguments,
                result = "apply_patch received function-call JSON payload",
                success = false,
            )
            is PendingPatch -> handlePatch(pending)
            else -> error("apply_patch requires a parsed pending patch event.")
        }.also { currentCoroutineContext().ensureActive() }
    }

    private suspend fun handlePatch(pending: PendingPatch): AgentCommit.CompletedTool {
        val gateway = gatewayProvider() ?: return StablePatch(
            callId = pending.callId,
            itemId = pending.itemId,
            diff = pending.diff,
            result = StablePatchToolExecutionResult.Failure(offlineGatewayFailureMessage(environmentId)),
        )
        val effectiveWorkdir = resolveRemoteSubpath(
            baseWorkdir = workingDirectoryProvider().toString(),
            overrideWorkdir = pending.diff.workdir,
        )
        val result = gateway.applyPatch(
            EnvironmentOperation.ApplyPatch(
                workingDirectory = effectiveWorkdir,
                patch = pending.diff.patch,
            ),
        )
        return when (result) {
            is RemoteExecutionResult.Failure -> StablePatch(
                callId = pending.callId,
                itemId = pending.itemId,
                diff = pending.diff,
                result = StablePatchToolExecutionResult.Failure(result.agentFacingMessage),
            )
            is RemoteExecutionResult.Success -> StablePatch(
                callId = pending.callId,
                itemId = pending.itemId,
                diff = pending.diff,
                result = StablePatchToolExecutionResult.Success(
                    PatchApplyResult(affectedPaths = pending.diff.toAffectedPaths()),
                ),
            )
        }
    }
}

internal fun createRemoteReadMediaTool(
    environmentId: EnvironmentId,
    workingDirectoryProvider: suspend () -> Path,
    gatewayProvider: () -> RemoteEnvironmentExecutionGateway?,
    canRequestOriginalImageDetail: Boolean = true,
): Tool = typedTool(
    spec = ReadMediaTools.spec,
    select = { it as? PendingReadMedia },
) { pending ->
    if (pending.arguments.path.isBlank()) {
        return@typedTool StableReadMedia(
            callId = pending.callId,
            itemId = pending.itemId,
            arguments = pending.arguments,
            result = StableReadMediaResult.Failure("`path` must not be blank"),
        )
    }
    val gateway = gatewayProvider() ?: return@typedTool StableReadMedia(
        callId = pending.callId,
        itemId = pending.itemId,
        arguments = pending.arguments,
        result = StableReadMediaResult.Failure(offlineGatewayFailureMessage(environmentId)),
    )
    val workingDir = workingDirectoryProvider().toString()
    val result = gateway.readMedia(
        EnvironmentOperation.ReadMedia(
            workingDirectory = workingDir,
            path = pending.arguments.path,
            maxBytes = PromptImages.MaxInputBytes,
        ),
    )
    when (result) {
        is RemoteExecutionResult.Failure -> StableReadMedia(
            callId = pending.callId,
            itemId = pending.itemId,
            arguments = pending.arguments,
            result = StableReadMediaResult.Failure(result.agentFacingMessage),
        )
        is RemoteExecutionResult.Success -> {
            try {
                val rawBytes = Base64.decode(result.value.dataBase64)
                val useOriginal = canRequestOriginalImageDetail && pending.arguments.detail == MediaDetail.Original
                val mode = if (useOriginal) PromptImageMode.Original else PromptImageMode.ResizeToFit
                val detail = if (useOriginal) MediaDetail.Original else MediaDetail.High
                val encodedImage = rawBytes.toPromptImage(mode, HostPromptImageTransformer)
                StableReadMedia(
                    callId = pending.callId,
                    itemId = pending.itemId,
                    arguments = pending.arguments,
                    result = StableReadMediaResult.Success(
                        ReadMediaToolOutput(
                            imageUrl = encodedImage.toDataUrl(),
                            detail = detail,
                        ),
                    ),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                StableReadMedia(
                    callId = pending.callId,
                    itemId = pending.itemId,
                    arguments = pending.arguments,
                    result = StableReadMediaResult.Failure(
                        error.message ?: "failed to decode remote media file: ${pending.arguments.path}",
                    ),
                )
            }
        }
    }
}

private fun Patch.toAffectedPaths(): PatchAffectedPaths {
    val added = mutableListOf<String>()
    val modified = mutableListOf<String>()
    val deleted = mutableListOf<String>()
    for (hunk in hunks) {
        when (hunk) {
            is AddFileHunk -> added += hunk.path
            is DeleteFileHunk -> deleted += hunk.path
            is UpdateFileHunk -> modified += (hunk.movePath ?: hunk.path)
        }
    }
    return PatchAffectedPaths(
        added = added,
        modified = modified,
        deleted = deleted,
    )
}

private fun offlineGatewayFailureMessage(environmentId: EnvironmentId): String =
    formatRemoteCallFailureForAgent(
        environmentId = environmentId,
        state = RemoteCallState.FailedNotDispatched(
            reason = NotDispatchedReason.EnvironmentOffline,
            message = "EnvironmentConnectionHub is not attached or environment '${environmentId.value}' is offline.",
        ),
    )

private fun resolveRemoteSubpath(baseWorkdir: String, overrideWorkdir: String?): String {
    val sub = overrideWorkdir?.trim()?.takeIf(String::isNotEmpty) ?: return baseWorkdir
    if (isRemoteAbsoluteOrHome(sub)) return sub
    val separator = if ('\\' in baseWorkdir && '/' !in baseWorkdir) "\\" else "/"
    val trimmedBase = baseWorkdir.trimEnd('/', '\\')
    return if (trimmedBase.isEmpty()) "$separator$sub" else "$trimmedBase$separator$sub"
}

private fun resolveRemoteQueryPath(query: DirectoryQuery): String {
    val raw = query.path.trim()
    if (raw == "." || isRemoteAbsoluteOrHome(raw) || query.launchBaseDirectory.isBlank()) {
        return raw
    }
    return resolveRemoteSubpath(query.launchBaseDirectory.trim(), raw)
}

private fun isRemoteAbsoluteOrHome(path: String): Boolean =
    path.startsWith("/") ||
        path == "~" ||
        path.startsWith("~/") ||
        path.startsWith("~\\") ||
        path.startsWith("\\\\") ||
        (path.length >= 3 && path[0].isLetter() && path[1] == ':' && (path[2] == '\\' || path[2] == '/'))

private fun nextRemoteChunkId(): String = buildString(6) {
    repeat(6) { append(Random.nextInt(16).toString(16)) }
}
