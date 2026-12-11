@file:OptIn(
    ExperimentalCoroutinesApi::class,
    kotlin.time.ExperimentalTime::class,
    kotlin.concurrent.atomics.ExperimentalAtomicApi::class,
)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.acp.backend.AcpLlmProvider
import io.github.stream29.kodex.acp.backend.DefaultAcpBridgeRegistry
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentcontext.contract.RemoteContextDocument
import io.github.stream29.kodex.agentcontext.contract.RemoteContextScan
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentstate.contract.KodexAgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatchToolExecutionResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMediaResult
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPatch
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.env.protocol.DisconnectReason
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.NotDispatchedReason
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.env.workspace.QualifiedCwd
import io.github.stream29.kodex.env.workspace.isCwdEnvironmentName
import io.github.stream29.kodex.openai.ToolSpec
import io.github.stream29.kodex.rpc.models.BackendChildDirectory
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.DirectoryListResult
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalStatus
import io.github.stream29.kodex.tool.applypatch.ApplyPatchTools
import io.github.stream29.kodex.tool.contract.Tool
import io.github.stream29.kodex.tool.contract.typedTool
import io.github.stream29.kodex.tool.readmedia.MediaDetail
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolOutput
import io.github.stream29.kodex.tool.readmedia.ReadMediaTools
import io.github.stream29.kodex.tool.unifiedexec.ExecCommandArguments
import io.github.stream29.kodex.tool.unifiedexec.SpawnTerminalArguments
import io.github.stream29.kodex.tool.unifiedexec.SpawnTerminalStart
import io.github.stream29.kodex.tool.unifiedexec.TerminalExecutionStatus
import io.github.stream29.kodex.tool.unifiedexec.truncateUnifiedExecOutputToTokenBudget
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
import io.github.stream29.kodex.utils.images.PromptImageMode
import io.github.stream29.kodex.utils.images.PromptImages
import io.github.stream29.kodex.utils.images.codec.HostPromptImageTransformer
import io.github.stream29.kodex.utils.images.toPromptImage
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import io.github.stream29.kodex.utils.shellclient.renderedBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.files.Path
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.io.encoding.Base64
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

private const val CloseShellSessionTimeoutMillis: Long = 1_000L

private val remoteToolLogger = io.github.oshai.kotlinlogging.KotlinLogging.logger {}

internal class MountedEnvironmentHub(
    val hub: EnvironmentConnectionHub,
    private val fallbackBackendUrl: () -> String = { "" },
) {
    fun backendUrl(): String = hub.backendUrlProvider().ifBlank(fallbackBackendUrl)
}

/**
 * Explicitly injected runtime bridge connecting Cloud Backend sessions to [EnvironmentConnectionHub].
 *
 * Every remote operation resolves the current durable workspace; no daemon is captured at runtime open.
 */
public class CloudEnvironmentRuntimeBridge(
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    initialHub: EnvironmentConnectionHub? = null,
    sharedRedis: SharedRedisClient? = null,
) {
    @Volatile
    internal var isSessionManuallyRenamed: suspend (AgentId) -> Boolean = { false }

    internal val terminalRedis: SharedRedisClient? = sharedRedis
    @Volatile
    private var attachedTerminalStore: EnvironmentTerminalStore? = null
    private val fallbackTerminalStore: EnvironmentTerminalStore? by lazy { sharedRedis?.let(::EnvironmentTerminalStore) }
    private val hubState = MutableStateFlow(initialHub?.let { MountedEnvironmentHub(it) })
    internal val hubs: Flow<EnvironmentConnectionHub?> = hubState.map { it?.hub }.distinctUntilChanged()
    private val stdioSettingsLock = Any()
    private var stdioSettings: StateFlow<BackendSettings>? = null

    internal fun attachTerminalStore(store: EnvironmentTerminalStore?) {
        attachedTerminalStore = store
    }

    internal fun currentTerminalStore(): EnvironmentTerminalStore? =
        attachedTerminalStore ?: currentHub()?.terminalStore ?: fallbackTerminalStore?.also { store ->
            currentHub()?.let { if (it.terminalStore == null) it.attachTerminalStore(store) }
        }

    public fun attachHub(hub: EnvironmentConnectionHub): Unit = attachHub(hub) { "" }

    internal fun attachHub(hub: EnvironmentConnectionHub, fallbackBackendUrl: () -> String): Unit = synchronized(stdioSettingsLock) {
        currentHub()?.takeIf { it !== hub }?.stdioMcp?.bindTargets(null)
        hub.stdioMcp.bindTargets(stdioSettings?.let { settings -> { settings.value.enabledStdioTargets() } })
        hubState.value = MountedEnvironmentHub(hub, fallbackBackendUrl)
    }

    public fun detachHub(hub: EnvironmentConnectionHub): Unit = synchronized(stdioSettingsLock) {
        if (currentHub() === hub) {
            hubState.value = null
            hub.stdioMcp.bindTargets(null)
        }
    }

    internal fun bindStdioSettings(settings: StateFlow<BackendSettings>) = synchronized(stdioSettingsLock) {
        check(stdioSettings == null) { "An MCP service is already bound to this environment bridge." }
        stdioSettings = settings
        currentHub()?.stdioMcp?.bindTargets { settings.value.enabledStdioTargets() }
    }

    internal fun refreshStdioSettings(settings: StateFlow<BackendSettings>) = synchronized(stdioSettingsLock) {
        if (stdioSettings === settings) currentHub()?.stdioMcp?.refreshTargets()
    }

    internal fun unbindStdioSettings(settings: StateFlow<BackendSettings>) = synchronized(stdioSettingsLock) {
        if (stdioSettings === settings) {
            stdioSettings = null
            currentHub()?.stdioMcp?.bindTargets(null)
        }
    }

    internal fun currentHub(): EnvironmentConnectionHub? = currentMount()?.hub

    internal fun currentMount(): MountedEnvironmentHub? = hubState.value

    public suspend fun getEnvironments(): List<EnvironmentDescriptor> {
        val hub = currentHub() ?: return emptyList()
        return withContext(dispatcher) { hub.refreshEnvironments() }
    }

    public fun getEnvironmentsFlow(): Flow<List<EnvironmentDescriptor>> =
        hubs.flatMapLatest { hub ->
            hub?.environments ?: flowOf(emptyList())
        }.distinctUntilChanged()

    public suspend fun revokeEnvironment(environmentId: EnvironmentId): Boolean {
        val hub = currentHub() ?: return false
        return hub.revokeEnvironment(environmentId)
    }

    public suspend fun invokeEnvironmentHook(
        hook: io.github.stream29.kodex.rpc.models.NotificationHook,
        payloadJson: String,
    ) {
        val hub = currentHub() ?: return
        val gateway = RemoteEnvironmentExecutionGateway(
            hub = hub,
            environmentId = EnvironmentId(hook.environmentId),
            agentId = null, // Never issue or inject AgentCli credentials for hooks.
        )
        val result = gateway.invokeEnvironmentHook(
            EnvironmentOperation.InvokeEnvironmentHook(
                hookName = hook.name,
                command = hook.command,
                payloadJson = payloadJson,
            ),
        )
        if (result is RemoteExecutionResult.Failure) {
            remoteToolLogger.warn {
                "Remote notification hook '${hook.name}' failed on env='${hook.environmentId}': ${result.agentFacingMessage}"
            }
        }
    }

    public suspend fun renameEnvironment(environmentId: EnvironmentId, displayName: String): EnvironmentDescriptor? {
        val hub = currentHub() ?: return null
        return hub.renameEnvironment(environmentId, displayName)
    }

    internal fun wrapDependencies(
        base: KodexAgentDependencies,
        acpBridgeRegistry: DefaultAcpBridgeRegistry,
        storageForAgent: suspend (AgentId) -> MutableKodexAgentStorage,
    ): KodexAgentDependencies = KodexAgentDependencies(
        client = base.client,
        modelCatalog = base.modelCatalog,
        contextSettings = base.contextSettings,
        shellSettings = base.shellSettings,
        clock = base.clock,
        turnStore = base.turnStore,
        additionalToolSpecs = base.additionalToolSpecs,
        toolSetFactory = { state, dependencies, invocationId ->
            base.toolSetFactory?.invoke(state, dependencies, invocationId)
                ?: createRemoteToolSet(state, invocationId, dependencies.clock)
        },
        acpProviderFactory = { agentId, cwd, config, dependencies ->
            base.acpProviderFactory?.create(agentId, cwd, config, dependencies)
                ?: AcpLlmProvider(
                    agentId = agentId,
                    registry = acpBridgeRegistry,
                    onAutoTitleUpdate = updateTitle@{ title ->
                        if (isSessionManuallyRenamed(agentId)) return@updateTitle
                        val storage = storageForAgent(agentId)
                        val frontier = storage.currentMainTrackFrontier()
                        if (frontier.mainTrackIndex < 0) return@updateTitle
                        val current = storage.getLastCommitsIn(
                            0..frontier.mainTrackIndex, AgentCommitType.SettingsTypes, limit = 1,
                            expectedRevertClock = frontier.revertClock,
                        ).lastOrNull()?.commit as? KodexAgentSettings ?: return@updateTitle
                        if (current.name == title || isSessionManuallyRenamed(agentId)) return@updateTitle
                        storage.commitIfAt(
                            frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex,
                            listOf(current.copy(name = title)), dependencies.clock.now(),
                        )
                    },
                )
        },
        remoteContextProvider = { agentId, cwd, sources ->
            base.remoteContextProvider?.invoke(agentId, cwd, sources)
                ?: provideRemoteContext(agentId, cwd, sources)
        },
        registeredEnvironmentNames = {
            currentHub()?.listEnvironments().orEmpty().associate { it.environmentId.value to it.displayName }
        },
        providerResolver = base.providerResolver,
        modelResolver = base.modelResolver,
    )

    internal fun createRemoteToolSet(
        state: KodexAgentState,
        invocationId: String,
        clock: Clock,
    ): Pair<List<Tool>, UnifiedExecClient> {
        val agentId = checkNotNull(state.storage.agentId) { "Remote execution requires a stored agent." }
        val workspaceStorage = state.storage as? PostgresAgentStorage
        val targetProvider: suspend () -> RemoteWorkspaceTarget = {
            val workspace = workspaceStorage?.getWorkspace()
                ?: state.storage.getSettingsAt(state.storage.latestIndex()).cwd
            val environmentId = EnvironmentId(workspace.environmentId)
            val gateway = currentHub()?.let { hub ->
                RemoteEnvironmentExecutionGateway(
                    hub = hub,
                    environmentId = environmentId,
                    agentId = agentId,
                    invocationId = invocationId,
                )
            }
            RemoteWorkspaceTarget(environmentId, workspace.path, gateway)
        }
        val execClient = RemoteUnifiedExecClient(
            targetProvider = targetProvider,
            terminalStoreProvider = ::currentTerminalStore,
            clock = clock,
        )
        val tools = listOf(
            RemoteApplyPatchTool(targetProvider),
            createRemoteReadMediaTool(targetProvider),
            object : Tool {
                override val spec = UnifiedExecTools.spawnTerminalSpec
                override suspend fun handle(pending: PendingToolCall): AgentCommit.CompletedTool =
                    error("spawn_terminal is handled in two phases by the runtime.")
                override fun close() = execClient.close()
            },
        )
        return tools to execClient
    }

    internal suspend fun provideRemoteContext(
        agentId: AgentId,
        workspace: AgentCwd,
        sources: AgentContextSourceSettings,
    ): RemoteContextScan {
        val targetEnvId = EnvironmentId(workspace.environmentId)
        val cwd = workspace.path
        val hub = currentHub() ?: return RemoteContextScan.Offline(null, emptyList())
        val gateway = RemoteEnvironmentExecutionGateway(
            hub = hub,
            environmentId = targetEnvId,
            agentId = agentId,
        )
        return when (
            val result = gateway.scanEnvironmentContext(
                EnvironmentOperation.ScanEnvironmentContext(
                    workingDirectory = cwd,
                    sources = sources,
                ),
            )
        ) {
            is RemoteExecutionResult.Success -> RemoteContextScan.Available(result.value.files.map { file ->
                RemoteContextDocument(
                    path = file.path,
                    scope = file.scope,
                    kind = file.kind,
                    content = file.content,
                )
            }, hub.listEnvironments().namedWorkspace(targetEnvId, cwd))
            is RemoteExecutionResult.Failure -> if (result.state.canDegradeContextScan()) {
                offlineContext(targetEnvId, cwd)
            } else {
                throw IllegalStateException(
                    "Failed to scan remote context on environment '${targetEnvId.value}': ${result.agentFacingMessage}",
                )
            }
        }
    }

    private fun offlineContext(boundId: EnvironmentId, cwd: String): RemoteContextScan.Offline {
        val hub = currentHub()
        val environments = hub?.listEnvironments().orEmpty()
        val online = environments.groupBy(EnvironmentDescriptor::displayName).values
            .mapNotNull { it.singleOrNull() }
            .filter {
                isCwdEnvironmentName(it.displayName) && it.status == EnvironmentStatus.Online &&
                    it.connectionGeneration != null && hub?.activeGeneration(it.environmentId) == it.connectionGeneration
            }
            .map(EnvironmentDescriptor::displayName)
            .sorted()
        return RemoteContextScan.Offline(environments.namedWorkspace(boundId, cwd), online)
    }

    private fun List<EnvironmentDescriptor>.namedWorkspace(id: EnvironmentId, cwd: String): QualifiedCwd? =
        firstOrNull { it.environmentId == id }?.displayName
            ?.takeIf(::isCwdEnvironmentName)?.let { QualifiedCwd(it, cwd) }

    public suspend fun validateEnvironmentDirectory(
        environmentId: String,
        query: DirectoryQuery,
    ): DirectoryValidationResult = validateDirectory(currentHub(), environmentId, query, requireAbsoluteOrHome = false)

    internal suspend fun validateDirectory(
        hub: EnvironmentConnectionHub?,
        environmentId: String,
        query: DirectoryQuery,
        requireAbsoluteOrHome: Boolean,
    ): DirectoryValidationResult {
        if (query.path.isBlank() || '\u0000' in query.path) {
            return DirectoryValidationResult.Failure(
                DirectoryQueryFailure.InvalidPath,
                details = "Directory path must not be blank or contain a NUL character.",
            )
        }
        if (hub == null) return DirectoryValidationResult.Failure(DirectoryQueryFailure.EnvironmentOffline)
        val id = try {
            EnvironmentId(environmentId)
        } catch (failure: IllegalArgumentException) {
            return DirectoryValidationResult.Failure(DirectoryQueryFailure.UnknownEnvironment, details = failure.businessDiagnostic())
        }
        val descriptor = hub.listEnvironments().firstOrNull { it.environmentId == id }
        descriptor.directoryAvailabilityFailure()?.let { return DirectoryValidationResult.Failure(it) }
        val gateway = RemoteEnvironmentExecutionGateway(hub, id)
        val targetPath = resolveRemoteQueryPath(query, checkNotNull(descriptor).osPlatform, requireAbsoluteOrHome)
            ?: return DirectoryValidationResult.Failure(
                DirectoryQueryFailure.InvalidLaunchBase,
                details = if (requireAbsoluteOrHome) "Changing environments requires an absolute or home-relative path."
                else "The directory path could not be resolved against the daemon's launch base.",
            )
        return when (val result = gateway.validateDirectory(EnvironmentOperation.ValidateDirectory(targetPath))) {
            is RemoteExecutionResult.Success -> {
                val validated = result.value
                val canonical = validated.canonicalPath
                if (validated.valid && !canonical.isNullOrBlank()) {
                    DirectoryValidationResult.Directory(canonical)
                } else {
                    DirectoryValidationResult.Failure(
                        reason = DirectoryQueryFailure.NotDirectory,
                        parentDirectory = validated.nearestExistingAncestor,
                        details = validated.error?.protectEnvironmentDiagnostic()?.takeIf(String::isNotBlank)
                            ?: "Daemon did not return a canonical directory path.".takeIf { validated.valid },
                    )
                }
            }
            is RemoteExecutionResult.Failure ->
                DirectoryValidationResult.Failure(result.directoryFailure(), details = result.agentFacingMessage)
        }
    }

    public suspend fun listEnvironmentDirectories(
        environmentId: String,
        query: DirectoryQuery,
    ): DirectoryListResult {
        val hub = currentHub()
        val validated = validateDirectory(hub, environmentId, query, requireAbsoluteOrHome = false)
        val canonicalDir = when (validated) {
            is DirectoryValidationResult.Directory -> validated.path
            is DirectoryValidationResult.Failure ->
                return DirectoryListResult.Failure(validated.reason, validated.parentDirectory, validated.details)
        }
        if (hub == null || currentHub() !== hub) return DirectoryListResult.Failure(
            DirectoryQueryFailure.EnvironmentOffline,
            details = "Environment connection hub changed after validating the directory.",
        )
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
            is RemoteExecutionResult.Failure ->
                DirectoryListResult.Failure(result.directoryFailure(), details = result.agentFacingMessage)
        }
    }
}

internal fun RemoteCallState.canDegradeContextScan(): Boolean = when (this) {
    is RemoteCallState.FailedNotDispatched -> reason == NotDispatchedReason.EnvironmentOffline
    is RemoteCallState.FailedDisconnectedUnknownOutcome -> true
    else -> false
}

internal data class RemoteWorkspaceTarget(
    val environmentId: EnvironmentId,
    val cwd: String,
    val gateway: RemoteEnvironmentExecutionGateway?,
)

/** Retires only this Agent's tools on the previous environment's current connection. */
internal suspend fun EnvironmentConnectionHub.retireAgentEnvironment(agentId: AgentId, environmentId: EnvironmentId) {
    val terminals = synchronized(stateLock) {
        liveSessions[environmentId]?.terminals?.values?.filterIsInstance<RemoteUnifiedExecProcessSession>().orEmpty()
    }
    terminals.filter { it.agentId == agentId }.forEach { it.retireIfBoundTo(environmentId) }
    val store = terminalStore ?: return
    val legacyRefs = terminals.mapTo(mutableSetOf()) { it.terminalId }
    val operations = CloudTerminalOperations(this, store)
    for (terminal in store.list(environmentId, agentId)) {
        if (terminal.status != EnvironmentTerminalStatus.Running || terminal.ref in legacyRefs) continue
        try {
            withTimeoutOrNull(CloseShellSessionTimeoutMillis) { operations.kill(null, terminal.ref) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            remoteToolLogger.warn(failure) { "Could not close retired terminal ${terminal.ref.value}." }
        }
    }
}

internal class RemoteUnifiedExecClient(
    private val targetProvider: suspend () -> RemoteWorkspaceTarget,
    private val terminalStoreProvider: () -> EnvironmentTerminalStore? = { null },
    private val clock: Clock = Clock.System,
) : UnifiedExecClient {
    private val inFlightStarts: AtomicInt = AtomicInt(0)
    private val mutableSessions: MutableStateFlow<Map<EnvironmentTerminalRef, RemoteUnifiedExecProcessSession>> =
        MutableStateFlow(emptyMap())

    override val activeSessions: StateFlow<Map<EnvironmentTerminalRef, UnifiedExecProcessSession>> =
        mutableSessions.asStateFlow()

    override val hasActiveResidencyClaim: Boolean
        get() = inFlightStarts.load() > 0 || mutableSessions.value.values.any { it.isAlive }

    override suspend fun spawnTerminal(arguments: SpawnTerminalArguments): SpawnTerminalStart {
        val store = terminalStoreProvider() ?: throw UnifiedExecToolException("Terminal storage is unavailable.")
        val (environmentId, baseWorkdir, targetGateway) = targetProvider()
        val gateway = targetGateway ?: throw UnifiedExecToolException(offlineGatewayFailureMessage(environmentId))
        val cwd = resolveRemoteSubpath(baseWorkdir, arguments.workdir)
        val startedAt = clock.now()
        val shell = arguments.shell?.path?.toString()
        val (result, owner) = gateway.execCommandWithSession(
            EnvironmentOperation.ExecCommand(
                command = arguments.cmd, workingDirectory = cwd, shell = shell, login = true, tty = true,
                yieldTimeMillis = 0L,
                maxOutputTokens = arguments.maxOutputTokens.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            ),
        )
        val output = when (result) {
            is RemoteExecutionResult.Failure -> throw UnifiedExecToolException(result.agentFacingMessage)
            is RemoteExecutionResult.Success -> result.value
        }
        val summary = store.register(
            EnvironmentTerminalRegistration(
                environmentId = environmentId,
                environmentName = gateway.hub.resolveEnvironmentName(environmentId),
                generation = owner?.generation ?: if (!output.running) ConnectionGeneration(1L)
                    else throw UnifiedExecToolException("The running terminal has no owning connection."),
                agentId = gateway.agentId,
                sessionId = if (!output.running) 0 else output.sessionId
                    ?: throw UnifiedExecToolException("The daemon did not return a terminal session ID."),
                registrationNonce = if (!output.running) "" else output.registrationNonce?.takeIf(String::isNotEmpty)
                    ?: throw UnifiedExecToolException("The daemon did not return a terminal registration nonce."),
                name = arguments.name, command = arguments.cmd, cwd = cwd, shell = shell,
                initialBytes = output.initialTerminalSourceBytes(), initialTotalByteCount = output.totalBytes,
                notifyOnExit = output.running && arguments.notifyOnExit,
                alreadyExited = !output.running,
                exitCode = output.exitCode,
            ),
        )
        val immediate = when {
            output.running && summary.status != EnvironmentTerminalStatus.Running ->
                snapshotTerminal(summary.ref, arguments.maxOutputTokens, startedAt, timedOut = false)
                    ?: throw UnifiedExecToolException("The initial terminal snapshot is no longer available.")
            !output.running || arguments.timeout == 0L -> UnifiedExecOutput(
                chunkId = nextRemoteChunkId(),
                wallTimeSeconds = (clock.now() - startedAt).inWholeMilliseconds.coerceAtLeast(0L) / 1_000.0,
                originalTokenCount = output.originalTokenCount ?: (output.output.encodeToByteArray().size + 3L) / 4L,
                output = output.output,
                terminalId = summary.ref,
                status = if (output.running) TerminalExecutionStatus.Running else TerminalExecutionStatus.Exited,
                exitCode = if (output.running) null else output.exitCode,
            )
            else -> null
        }
        return SpawnTerminalStart(summary.ref, immediate)
    }

    override suspend fun snapshotTerminal(
        terminalId: EnvironmentTerminalRef,
        maxOutputTokens: Long,
        startedAt: Instant,
        timedOut: Boolean,
    ): UnifiedExecOutput? {
        val store = terminalStoreProvider() ?: return null
        // Read again after output if it became terminal between reads, so a final status never
        // describes a snapshot taken before the final bytes arrived.
        var summary = store.get(terminalId) ?: return null
        var slice = (store.readOutput(terminalId, 0uL, UInt.MAX_VALUE) as? ReadTerminalResult.Chunk)?.slice ?: return null
        if (summary.status == EnvironmentTerminalStatus.Running) {
            summary = store.get(terminalId) ?: return null
            if (summary.status != EnvironmentTerminalStatus.Running) {
                slice = (store.readOutput(terminalId, 0uL, UInt.MAX_VALUE) as? ReadTerminalResult.Chunk)?.slice ?: return null
            }
        }
        val formatted = slice.renderedBytes().decodeToString().truncateUnifiedExecOutputToTokenBudget(maxOutputTokens)
        val status = when (summary.status) {
            EnvironmentTerminalStatus.Running -> TerminalExecutionStatus.Running
            EnvironmentTerminalStatus.Exited -> TerminalExecutionStatus.Exited
            EnvironmentTerminalStatus.Disconnected -> TerminalExecutionStatus.Disconnected
        }
        return UnifiedExecOutput(
            chunkId = nextRemoteChunkId(),
            wallTimeSeconds = (clock.now() - startedAt).inWholeMilliseconds.coerceAtLeast(0L) / 1_000.0,
            exitCode = summary.exitCode,
            originalTokenCount = maxOf(formatted.originalTokenCount, ((slice.totalByteCount + 3uL) / 4uL).toLong()),
            output = formatted.text, terminalId = terminalId, status = status,
            timedOut = timedOut && status == TerminalExecutionStatus.Running,
        )
    }

    override suspend fun execCommand(arguments: ExecCommandArguments): UnifiedExecOutput {
        if (arguments.command.isBlank()) throw UnifiedExecToolException("`cmd` must not be blank.")
        if (arguments.yieldTimeMillis < 0) throw UnifiedExecToolException("`yield_time_ms` must not be negative.")
        if (arguments.maxOutputTokens < 0) throw UnifiedExecToolException("`max_output_tokens` must not be negative.")

        // Hold residency claim BEFORE process start registration (§1.3).
        inFlightStarts.incrementAndFetch()
        try {
            val (environmentId, baseWorkdir, targetGateway) = targetProvider()
            val gateway = targetGateway ?: throw UnifiedExecToolException(
                offlineGatewayFailureMessage(environmentId),
            )
            val effectiveWorkdir = resolveRemoteSubpath(baseWorkdir, arguments.workdir)
            val clampedYieldMillis = arguments.yieldTimeMillis.coerceIn(
                UnifiedExecMinimumYieldTimeMillis,
                UnifiedExecMaximumYieldTimeMillis,
            )
            val maxTokens = arguments.maxOutputTokens.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val started = TimeSource.Monotonic.markNow()

            val (result, ownerSession) = gateway.execCommandWithSession(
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
                    val approxTokens = shellOutput.originalTokenCount ?: run {
                        val byteCount = if (shellOutput.totalBytes > 0uL) {
                            shellOutput.totalBytes.coerceAtMost(Long.MAX_VALUE.toULong()).toLong()
                        } else {
                            shellOutput.output.encodeToByteArray().size.toLong()
                        }
                        (byteCount + 3L) / 4L
                    }
                    if (shellOutput.running) {
                        val remoteSessionId = shellOutput.sessionId
                            ?: throw UnifiedExecToolException("The daemon did not register the running terminal.")
                        val nonce = shellOutput.registrationNonce?.takeIf { it.isNotEmpty() }
                            ?: throw UnifiedExecToolException("The daemon did not return a terminal registration nonce.")
                        val live = ownerSession
                            ?: throw UnifiedExecToolException("The running terminal has no owning connection.")
                        val store = terminalStoreProvider()
                        val registeredSummary = store?.register(
                            EnvironmentTerminalRegistration(
                                environmentId = environmentId,
                                environmentName = gateway.hub.resolveEnvironmentName(environmentId),
                                generation = live.generation,
                                agentId = gateway.agentId,
                                sessionId = remoteSessionId,
                                registrationNonce = nonce,
                                name = arguments.name,
                                command = arguments.command,
                                cwd = effectiveWorkdir,
                                shell = arguments.shell?.path?.toString(),
                                initialBytes = shellOutput.initialTerminalSourceBytes(),
                                initialTotalByteCount = shellOutput.totalBytes,
                            ),
                        )
                        val remoteSession = RemoteUnifiedExecProcessSession(
                            ownerScope = live.wsSession,
                            environmentId = environmentId,
                            hub = gateway.hub,
                            ownerSession = live,
                            sessionId = remoteSessionId,
                            registrationNonce = nonce,
                            cwd = Path(effectiveWorkdir),
                            arguments = arguments,
                            gateway = gateway,
                            terminalStore = store,
                            terminalId = registeredSummary?.ref ?: EnvironmentTerminalRef.random(),
                            onEvict = ::evictIfSame,
                        )
                        mutableSessions.update { current -> current + (remoteSession.terminalId to remoteSession) }
                        val registeredLive = synchronized(gateway.hub.stateLock) {
                            if (!live.closed && gateway.hub.liveSessions[environmentId] === live) {
                                if (registeredSummary == null || registeredSummary.status == EnvironmentTerminalStatus.Running) {
                                    live.terminals[remoteSessionId] = remoteSession
                                }
                                true
                            } else {
                                false
                            }
                        }
                        val earlyExit = registeredSummary?.exitCode
                        if (earlyExit != null) {
                            remoteSession.onRemoteExited(earlyExit)
                        } else if (!registeredLive || registeredSummary?.status == EnvironmentTerminalStatus.Disconnected) {
                            remoteSession.onConnectionLost(live.disconnect ?: EnvironmentDisconnect(DisconnectReason.SocketClosed))
                            store?.markDisconnectedByRef(remoteSession.terminalId)
                        }
                        UnifiedExecOutput(
                            chunkId = nextRemoteChunkId(),
                            wallTimeSeconds = wallSeconds,
                            exitCode = earlyExit,
                            originalTokenCount = approxTokens,
                            output = shellOutput.output,
                            terminalId = remoteSession.terminalId,
                        )
                    } else {
                        UnifiedExecOutput(
                            chunkId = nextRemoteChunkId(),
                            wallTimeSeconds = wallSeconds,
                            exitCode = shellOutput.exitCode,
                            originalTokenCount = approxTokens,
                            output = shellOutput.output,
                        )
                    }
                }
            }
        } finally {
            inFlightStarts.decrementAndFetch()
        }
    }

    /** Retire handles immediately and close only on their original connection, never the new daemon. */
    fun retireEnvironment(environmentId: EnvironmentId) {
        mutableSessions.value.values.forEach { it.retireIfBoundTo(environmentId) }
    }

    private fun evictIfSame(session: RemoteUnifiedExecProcessSession) {
        mutableSessions.update { current ->
            if (current[session.terminalId] === session) current - session.terminalId else current
        }
    }

    override fun close() {
        val snapshot = mutableSessions.value.values.toList()
        mutableSessions.value = emptyMap()
        val aliveSessions = snapshot.filter { it.isAlive }
        snapshot.forEach { it.cancelRetention() }
        if (aliveSessions.isNotEmpty()) {
            // Send bounded CloseShellSession to each alive terminal's exact live connection.
            runCatching {
                runBlocking {
                    withTimeoutOrNull(CloseShellSessionTimeoutMillis) {
                        for (session in aliveSessions) {
                            session.closeBoundedOnOwnerSession()
                        }
                    }
                }
            }
        }
    }
}

internal class RemoteUnifiedExecProcessSession(
    private val ownerScope: CoroutineScope,
    private val environmentId: EnvironmentId,
    private val hub: EnvironmentConnectionHub,
    private val ownerSession: LiveAgentSession,
    override val sessionId: Int,
    override val registrationNonce: String,
    override val cwd: Path,
    override val arguments: ExecCommandArguments,
    private val gateway: RemoteEnvironmentExecutionGateway,
    private val terminalStore: EnvironmentTerminalStore? = null,
    override val terminalId: EnvironmentTerminalRef,
    private val onEvict: (RemoteUnifiedExecProcessSession) -> Unit,
) : UnifiedExecProcessSession, RemoteTerminalHandle {
    val agentId: AgentId? get() = gateway.agentId
    private val terminalStateLock = Any()
    private val mutableExitCode: MutableStateFlow<Int?> = MutableStateFlow(null)
    override val exitCode: StateFlow<Int?> = mutableExitCode.asStateFlow()

    private val mutableUnavailable: MutableStateFlow<String?> = MutableStateFlow(null)
    override val unavailableState: StateFlow<String?> = mutableUnavailable.asStateFlow()

    @Volatile
    private var retentionJob: Job? = null

    override fun onRemoteExited(exitCode: Int) {
        val changed = synchronized(terminalStateLock) {
            mutableUnavailable.value == null && mutableExitCode.compareAndSet(null, exitCode)
        }
        if (changed) {
            unregisterFromOwnerSession()
            scheduleRetentionEviction()
        }
    }

    override fun onConnectionLost(disconnect: EnvironmentDisconnect) {
        markUnavailable("${disconnect.describe(environmentId, ownerSession.generation)} Terminal ${terminalId.value} is unavailable.")
    }

    private fun markUnavailable(reasonText: String): Boolean {
        val changed = synchronized(terminalStateLock) {
            mutableExitCode.value == null && mutableUnavailable.compareAndSet(null, reasonText)
        }
        if (changed) {
            unregisterFromOwnerSession()
            scheduleRetentionEviction()
        }
        return changed
    }

    fun retireIfBoundTo(previousEnvironment: EnvironmentId) {
        if (environmentId != previousEnvironment) return
        if (markUnavailable("Agent changed environments; terminal ${terminalId.value} on '${environmentId.value}' is unavailable.")) {
            ownerScope.launch {
                try {
                    requestRemoteClose()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    remoteToolLogger.warn(failure) { "Could not close retired terminal ${terminalId.value}." }
                }
            }
        }
    }

    private fun unregisterFromOwnerSession() {
        synchronized(hub.stateLock) {
            if (ownerSession.terminals[sessionId] === this) {
                ownerSession.terminals.remove(sessionId)
            }
        }
    }

    private fun scheduleRetentionEviction() {
        if (retentionJob != null) return
        retentionJob = ownerScope.launch {
            delay(UnifiedExecCompletedSessionRetentionMillis.milliseconds)
        }.also { job ->
            job.invokeOnCompletion { onEvict(this) }
        }
    }

    fun cancelRetention() {
        retentionJob?.cancel()
    }

    override suspend fun readOutput(offset: ULong, limit: UInt): StdoutSlice {
        val store = terminalStore
        if (store != null) {
            when (val cached = store.readOutput(terminalId, offset, limit)) {
                is ReadTerminalResult.Chunk -> return cached.slice
                is ReadTerminalResult.OffsetOutOfRange -> return StdoutSlice(
                    head = byteArrayOf(),
                    tail = byteArrayOf(),
                    omittedByteCount = 0uL,
                    offset = cached.totalByteCount,
                    nextOffset = cached.totalByteCount,
                    totalByteCount = cached.totalByteCount,
                )
                ReadTerminalResult.NotRetained -> throw UnifiedExecToolException("Terminal output at offset $offset is no longer retained.")
                ReadTerminalResult.NotFound -> Unit
            }
        }
        throw UnifiedExecToolException(
            unavailableReason ?: "Terminal ${terminalId.value} is no longer registered.",
        )
    }

    override suspend fun writeStdin(chars: String, closeInput: Boolean) {
        unavailableReason?.let { reason ->
            throw UnifiedExecToolException(reason)
        }
        val result = gateway.writeStdinOnSession(
            session = ownerSession,
            operation = EnvironmentOperation.WriteStdin(
                sessionId = sessionId,
                registrationNonce = registrationNonce,
                chars = chars,
                yieldTimeMillis = 0L,
                closeInput = closeInput,
            ),
        )
        when (result) {
            is RemoteExecutionResult.Failure -> throw UnifiedExecToolException(result.agentFacingMessage)
            is RemoteExecutionResult.Success -> {
                val out = result.value
                val store = terminalStore
                if (store != null) {
                    if (closeInput) {
                        store.markStdinClosed(terminalId)
                    }
                    if (!out.running && out.exitCode != null) {
                        store.markExitedByRef(terminalId, out.exitCode!!)
                    }
                }
                if (!out.running && out.exitCode != null) {
                    onRemoteExited(out.exitCode!!)
                }
            }
        }
    }

    internal suspend fun closeBoundedOnOwnerSession() {
        if (!isAlive) return
        val exit = requestRemoteClose()
        if (exit != null) {
            onRemoteExited(exit)
        } else {
            onConnectionLost(ownerSession.disconnect ?: EnvironmentDisconnect(DisconnectReason.SocketClosed))
        }
    }

    private suspend fun requestRemoteClose(): Int? {
        val closed = withTimeoutOrNull(CloseShellSessionTimeoutMillis) {
            runCatching {
                gateway.closeShellSessionOnSession(
                    session = ownerSession,
                    operation = EnvironmentOperation.CloseShellSession(
                        sessionId = sessionId,
                        registrationNonce = registrationNonce,
                    ),
                )
            }.getOrNull()
        }
        val exitCode = (closed as? RemoteExecutionResult.Success)?.value?.exitCode
        if (exitCode != null) {
            terminalStore?.markExitedByRef(terminalId, exitCode)
        }
        return exitCode
    }

    override fun close() {
        if (!isAlive) return
        ownerScope.launch {
            withContext(NonCancellable) {
                closeBoundedOnOwnerSession()
            }
        }
    }
}

internal class RemoteApplyPatchTool(
    private val targetProvider: suspend () -> RemoteWorkspaceTarget,
) : Tool {
    override val spec: ToolSpec = ApplyPatchTools.spec

    override fun close(): Unit = Unit

    override suspend fun handle(pending: PendingToolCall): AgentCommit.CompletedTool {
        currentCoroutineContext().ensureActive()
        return when (pending) {
            is PendingPatch -> handlePatch(pending)
            else -> error("apply_patch requires a parsed pending patch event.")
        }.also { currentCoroutineContext().ensureActive() }
    }

    private suspend fun handlePatch(pending: PendingPatch): AgentCommit.CompletedTool {
        val (environmentId, cwd, gateway) = targetProvider()
        gateway ?: return StablePatch(
            callId = pending.callId,
            itemId = pending.itemId,
            diff = pending.diff,
            result = StablePatchToolExecutionResult.Failure(offlineGatewayFailureMessage(environmentId)),
        )
        val effectiveWorkdir = resolveRemoteSubpath(
            baseWorkdir = cwd,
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
    targetProvider: suspend () -> RemoteWorkspaceTarget,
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
    val (environmentId, workingDir, gateway) = targetProvider()
    gateway ?: return@typedTool StableReadMedia(
        callId = pending.callId,
        itemId = pending.itemId,
        arguments = pending.arguments,
        result = StableReadMediaResult.Failure(offlineGatewayFailureMessage(environmentId)),
    )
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

private fun EnvironmentDescriptor?.directoryAvailabilityFailure(): DirectoryQueryFailure? = when (this?.status) {
    null -> DirectoryQueryFailure.UnknownEnvironment
    EnvironmentStatus.Online -> null
    EnvironmentStatus.Offline -> DirectoryQueryFailure.EnvironmentOffline
    EnvironmentStatus.Revoked -> DirectoryQueryFailure.EnvironmentRevoked
}

private fun RemoteExecutionResult.Failure.directoryFailure(): DirectoryQueryFailure = when (val failure = state) {
    is RemoteCallState.FailedNotDispatched ->
        if (failure.reason == NotDispatchedReason.EnvironmentOffline) DirectoryQueryFailure.EnvironmentOffline
        else DirectoryQueryFailure.FileSystem
    is RemoteCallState.FailedDisconnectedUnknownOutcome ->
        if (failure.reason == DisconnectReason.EnvironmentRevoked) DirectoryQueryFailure.EnvironmentRevoked
        else DirectoryQueryFailure.EnvironmentOffline
    else -> DirectoryQueryFailure.FileSystem
}

internal fun resolveRemoteQueryPath(
    query: DirectoryQuery,
    platform: OsPlatform,
    requireAbsoluteOrHome: Boolean,
): String? {
    val raw = query.path
    val base = query.launchBaseDirectory
    val windows = platform == OsPlatform.Windows
    fun isAbsolute(path: String): Boolean = if (windows) {
        path.startsWith("\\\\") || path.startsWith("//") ||
            (path.length >= 3 && path[0].isLetter() && path[1] == ':' && path[2] in "/\\")
    } else path.startsWith("/")
    if (raw == "~" || raw.startsWith("~/") || (windows && raw.startsWith("~\\")) || isAbsolute(raw)) return raw
    if (requireAbsoluteOrHome) return null
    if (base.isEmpty()) return raw
    if (!isAbsolute(base) || '\u0000' in base) return null
    if (!windows) return "${base.trimEnd('/')}/$raw"
    // Avoid inheriting an unrelated drive's current working directory on the daemon.
    if (raw.getOrNull(1) == ':' || raw.firstOrNull() in listOf('/', '\\')) return null
    return "${base.trimEnd('/', '\\')}\\$raw"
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
