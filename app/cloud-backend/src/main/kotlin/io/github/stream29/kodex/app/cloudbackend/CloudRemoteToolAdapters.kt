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
import io.github.stream29.kodex.agentstorage.cleanmodels.DynamicEventId
import io.github.stream29.kodex.agentstorage.cleanmodels.encode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatchToolExecutionResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMediaResult
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPatch
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.lookupRootAgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicTerminalEventState
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.readDynamicTerminalState
import io.github.stream29.kodex.tool.spawnterminal.BoundTerminalRecoveryResult
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.DisconnectReason
import io.github.stream29.kodex.env.protocol.ContextWorkingDirectoryStatus
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.FileReadOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.FileKind
import io.github.stream29.kodex.env.protocol.NotDispatchedReason
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.env.protocol.normalizeOptionalEnvironmentDisplayName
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
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import io.github.stream29.kodex.tool.applypatch.ApplyPatchTools
import io.github.stream29.kodex.tool.contract.Tool
import io.github.stream29.kodex.tool.contract.typedTool
import io.github.stream29.kodex.tool.readmedia.MediaDetail
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolOutput
import io.github.stream29.kodex.tool.readmedia.ReadMediaTools
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalClient
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalOutput
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalProcessSession
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalStart
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalToolException
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalTools
import io.github.stream29.kodex.tool.spawnterminal.TerminalExecutionStatus
import io.github.stream29.kodex.tool.spawnterminal.truncateSpawnTerminalOutputToTokenBudget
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
import io.github.stream29.kodex.utils.shellclient.renderedBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Instant

private const val KillTerminalTimeoutMillis: Long = 1_000L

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
    database: PostgresDatabase? = null,
) {
    internal val terminalRedis: SharedRedisClient? = sharedRedis
    @Volatile
    private var attachedDatabase: PostgresDatabase? = database
    @Volatile
    private var attachedTerminalStore: EnvironmentTerminalStore? = null
    private val fallbackTerminalStore: EnvironmentTerminalStore? by lazy { sharedRedis?.let(::EnvironmentTerminalStore) }
    private val hubState = MutableStateFlow(initialHub?.let { MountedEnvironmentHub(it) })
    internal val hubs: Flow<EnvironmentConnectionHub?> = hubState.map { it?.hub }.distinctUntilChanged()
    private val stdioSettingsLock = Any()
    private var stdioSettings: StateFlow<BackendSettings>? = null

    internal fun attachDatabase(database: PostgresDatabase?) {
        attachedDatabase = database
    }

    internal fun currentDatabase(): PostgresDatabase? = attachedDatabase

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
        loadAgentPath: (suspend (AgentId) -> List<Int>)? = base.loadAgentPath,
        readCompletionStatus: (suspend (AgentId) -> AgentCompletionOutcome?)? = base.readCompletionStatus,
        shellRepository: EnvironmentShellRepository? = null,
    ): KodexAgentDependencies = KodexAgentDependencies(
        client = base.client,
        modelCatalog = base.modelCatalog,
        contextSettings = base.contextSettings,
        clock = base.clock,
        turnStore = base.turnStore,
        loadAgentPath = loadAgentPath,
        readCompletionStatus = readCompletionStatus,
        availableShellsProvider = base.availableShellsProvider ?: shellRepository?.let { repository ->
            { environmentId -> readAvailableShellNames(repository, environmentId) }
        },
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
        resolveResponses = base.resolveResponses,
        modelResolver = base.modelResolver,
    )

    internal fun createRemoteToolSet(
        state: KodexAgentState,
        invocationId: String,
        clock: Clock,
    ): Pair<List<Tool>, SpawnTerminalClient> {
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
        val spawnTerminalClient = RemoteSpawnTerminalClient(
            targetProvider = targetProvider,
            terminalStoreProvider = ::currentTerminalStore,
            clock = clock,
            databaseProvider = ::currentDatabase,
        )
        val tools = listOf(
            RemoteApplyPatchTool(targetProvider),
            createRemoteReadMediaTool(targetProvider),
            object : Tool {
                override val spec = SpawnTerminalTools.spec
                override suspend fun handle(pending: PendingToolCall): AgentCommit.CompletedTool =
                    error("spawn_terminal is handled in two phases by the runtime.")
                override fun close() = spawnTerminalClient.close()
            },
        )
        return tools to spawnTerminalClient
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
            is RemoteExecutionResult.Success -> {
                val scan = result.value
                val qualifiedCwd = hub.listEnvironments().namedWorkspace(targetEnvId, cwd)
                val documents = scan.files.map { file ->
                    RemoteContextDocument(
                        path = file.path,
                        scope = file.scope,
                        kind = file.kind,
                        content = file.content,
                    )
                }
                when (scan.workingDirectoryStatus) {
                    ContextWorkingDirectoryStatus.Available ->
                        RemoteContextScan.Available(documents, qualifiedCwd, scan.truncated)
                    ContextWorkingDirectoryStatus.MissingOrNotDirectory -> {
                        check(documents.all { it.scope == "user" }) {
                            "Invalid context scan: project documents returned for an unavailable working directory."
                        }
                        RemoteContextScan.WorkingDirectoryMissing(documents, qualifiedCwd, scan.truncated)
                    }
                }
            }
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
        return when (val result = gateway.statFile(EnvironmentOperation.StatFile(targetPath))) {
            is RemoteExecutionResult.Success -> {
                val validated = result.value
                val canonical = validated.canonicalPath
                if (validated.exists && validated.kind == FileKind.Directory && validated.readable) {
                    DirectoryValidationResult.Directory(canonical)
                } else {
                    DirectoryValidationResult.Failure(
                        reason = DirectoryQueryFailure.NotDirectory,
                        parentDirectory = validated.nearestExistingAncestor,
                        details = when {
                            !validated.exists -> "Path does not exist."
                            validated.kind != FileKind.Directory -> "Path is not a directory."
                            else -> "Directory is not readable."
                        },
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
        return when (val result = gateway.listDirectory(
            EnvironmentOperation.ListDirectory(canonicalDir, directoriesOnly = true, maxEntries = Int.MAX_VALUE),
        )) {
            is RemoteExecutionResult.Success -> {
                val listing = result.value
                val children = listing.entries.map { BackendChildDirectory(path = it.path, name = it.name) }
                DirectoryListResult.Directories(
                    directory = listing.canonicalPath,
                    parentDirectory = listing.parentPath,
                    children = children,
                )
            }
            is RemoteExecutionResult.Failure ->
                DirectoryListResult.Failure(result.directoryFailure(), details = result.agentFacingMessage)
        }
    }
}

internal suspend fun readAvailableShellNames(
    repository: EnvironmentShellRepository,
    environmentId: String,
): List<String> {
    val parsedId = try {
        EnvironmentId(environmentId)
    } catch (_: IllegalArgumentException) {
        return emptyList()
    }
    val catalog = try {
        repository.getCatalog(parsedId)
    } catch (rejected: BusinessRejected) {
        if (rejected.code == BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY) {
            return emptyList()
        }
        throw rejected
    }
    return catalog.shells.asSequence()
        .filter { it.available }
        .map { it.name }
        .distinct()
        .sorted()
        .toList()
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

/** Retires only this Agent's running terminals on the previous environment. */
internal suspend fun EnvironmentConnectionHub.retireAgentEnvironment(agentId: AgentId, environmentId: EnvironmentId) {
    val store = terminalStore ?: return
    val operations = CloudTerminalOperations(this, store)
    for (terminal in store.list(environmentId, agentId)) {
        if (terminal.lifecycle != TerminalLifecycle.Running) continue
        try {
            withTimeoutOrNull(KillTerminalTimeoutMillis) { operations.kill(null, terminal.ref) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            remoteToolLogger.warn(failure) { "Could not close retired terminal ${terminal.ref.value}." }
        }
    }
}

internal class RemoteSpawnTerminalClient(
    private val targetProvider: suspend () -> RemoteWorkspaceTarget,
    private val terminalStoreProvider: () -> EnvironmentTerminalStore? = { null },
    private val clock: Clock = Clock.System,
    private val databaseProvider: () -> PostgresDatabase? = { null },
) : SpawnTerminalClient {
    private val inFlightStarts: AtomicInt = AtomicInt(0)
    private val emptySessions: StateFlow<Map<EnvironmentTerminalRef, SpawnTerminalProcessSession>> =
        MutableStateFlow<Map<EnvironmentTerminalRef, SpawnTerminalProcessSession>>(emptyMap()).asStateFlow()

    override val activeSessions: StateFlow<Map<EnvironmentTerminalRef, SpawnTerminalProcessSession>> = emptySessions

    override val hasActiveResidencyClaim: Boolean
        get() = inFlightStarts.load() > 0

    override suspend fun spawnTerminal(
        arguments: SpawnTerminalArguments,
        terminalId: EnvironmentTerminalRef,
        dispatchTicket: String,
    ): SpawnTerminalStart = spawnTerminal(arguments, terminalId, dispatchTicket, null)

    override suspend fun spawnTerminal(
        arguments: SpawnTerminalArguments,
        terminalId: EnvironmentTerminalRef,
        dispatchTicket: String,
        prepareDeadline: Instant?,
    ): SpawnTerminalStart {
        inFlightStarts.incrementAndFetch()
        try {
            val store = terminalStoreProvider() ?: throw SpawnTerminalToolException("Terminal storage is unavailable.")
            val db = databaseProvider()
            val deadlineMs = prepareDeadline?.toEpochMilliseconds() ?: when (val state = db?.readDynamicTerminalState(terminalId)) {
                null -> null // Standalone clients have no PG preparation row.
                is DynamicTerminalEventState.Preparing -> state.deadline?.takeIf { state.payload.dispatchTicket == dispatchTicket }
                    ?.toEpochMilliseconds() ?: throw SpawnTerminalToolException("Invalid preparing ticket for ${terminalId.value}.")
                else -> throw SpawnTerminalToolException("Terminal ${terminalId.value} is no longer preparing.")
            }
            suspend fun freezeAndRetireIfUnclaimed(reason: String) {
                withContext(NonCancellable) {
                    val frozen = runCatching { store.freezePreparingTicket(terminalId, dispatchTicket) }.getOrDefault(false)
                    if (frozen && db != null) {
                        runCatching { retireTerminalPreparingInPg(db, terminalId, dispatchTicket, reason) }
                    }
                }
            }
            val (environmentId, baseWorkdir, targetGateway) = targetProvider()
            val gateway = targetGateway ?: run {
                freezeAndRetireIfUnclaimed("TERMINAL_ENVIRONMENT_OFFLINE")
                throw SpawnTerminalToolException(offlineGatewayFailureMessage(environmentId))
            }
            val cwd = resolveRemoteSubpath(baseWorkdir, arguments.workdir)
            val resolvedShell = try {
                gateway.hub.resolveShell(environmentId, arguments.shell)
            } catch (rejected: BusinessRejected) {
                freezeAndRetireIfUnclaimed("TERMINAL_SHELL_INVALID")
                throw SpawnTerminalToolException(
                    rejected.message ?: "Shell '${arguments.shell.orEmpty()}' is not registered on '${environmentId.value}'.",
                    rejected,
                )
            }
            val startedAt = clock.now()
            val rootAgentId = if (db != null && gateway.agentId != null) {
                runCatching { db.suspendTransaction { lookupRootAgentId(gateway.agentId) } }.getOrNull()
            } else {
                null
            }
            try {
                store.reserveTerminalTicket(
                    ref = terminalId,
                    dispatchTicket = dispatchTicket,
                    prepareDeadlineEpochMs = deadlineMs,
                    environmentId = environmentId,
                    environmentName = gateway.hub.resolveEnvironmentName(environmentId),
                    agentId = gateway.agentId,
                    rootAgentId = rootAgentId,
                    notifyOnExit = arguments.notifyOnExit,
                    name = arguments.name,
                    command = arguments.cmd,
                    cwd = cwd,
                    shell = resolvedShell.name,
                    ttlSeconds = null,
                )
            } catch (cancelled: CancellationException) {
                freezeAndRetireIfUnclaimed("TERMINAL_PREPARE_CANCELLED")
                throw cancelled
            } catch (failure: Exception) {
                freezeAndRetireIfUnclaimed("TERMINAL_PREPARE_FAILED")
                throw SpawnTerminalToolException(
                    failure.message ?: "Terminal dispatch ticket for ${terminalId.value} could not be reserved.",
                    failure,
                )
            }
            val claimed = try {
                store.claimDispatchTicket(terminalId, dispatchTicket, deadlineMs)
            } catch (cancelled: CancellationException) {
                freezeAndRetireIfUnclaimed("TERMINAL_PREPARE_CANCELLED")
                throw cancelled
            } catch (failure: Exception) {
                freezeAndRetireIfUnclaimed("TERMINAL_PREPARE_FAILED")
                throw SpawnTerminalToolException(
                    failure.message ?: "Terminal dispatch ticket for ${terminalId.value} could not be claimed.",
                    failure,
                )
            }
            if (!claimed) {
                freezeAndRetireIfUnclaimed("TERMINAL_TICKET_FROZEN")
                throw SpawnTerminalToolException(
                    "Terminal dispatch ticket for ${terminalId.value} expired or was frozen before dispatch.",
                )
            }
            val result = gateway.spawnTerminal(
                EnvironmentOperation.SpawnTerminal(
                    terminalId = terminalId,
                    command = arguments.cmd,
                    workingDirectory = cwd,
                    shellSpec = resolvedShell,
                    login = true,
                    tty = true,
                ),
            )
            if (result is RemoteExecutionResult.Failure) {
                if (result.state !is RemoteCallState.FailedDisconnectedUnknownOutcome) {
                    withContext(NonCancellable) {
                        store.rollbackSpawn(terminalId, environmentId, gateway.agentId, dispatchTicket)
                        if (db != null) {
                            runCatching { retireTerminalPreparingInPg(db, terminalId, dispatchTicket, "TERMINAL_SPAWN_FAILED") }
                        }
                    }
                }
                throw SpawnTerminalToolException(result.agentFacingMessage)
            }
            if (db != null) {
                withContext(NonCancellable) {
                    runCatching { confirmTerminalStartedInPg(db, terminalId, dispatchTicket) }
                        .onFailure { failure ->
                            remoteToolLogger.warn(failure) {
                                "Failed to confirm terminal ${terminalId.value} started in PostgreSQL; exit bridge remains authoritative."
                            }
                        }
                }
            }
            val exitedEventId = DynamicEventId.Exited(terminalId).encode()
            val immediate = if (arguments.timeout == 0L) {
                snapshotTerminal(terminalId, arguments.maxOutputTokens, startedAt, timedOut = false)
                    ?: SpawnTerminalOutput(
                        chunkId = nextRemoteChunkId(),
                        wallTimeSeconds = (clock.now() - startedAt).inWholeMilliseconds.coerceAtLeast(0L) / 1_000.0,
                        exitCode = null,
                        originalTokenCount = 0L,
                        output = "",
                        terminalId = terminalId,
                        status = TerminalExecutionStatus.Running,
                        shell = resolvedShell.name,
                        exitedEventId = exitedEventId,
                    )
            } else {
                null
            }
            return SpawnTerminalStart(terminalId, immediate)
        } finally {
            inFlightStarts.decrementAndFetch()
        }
    }

    override suspend fun recoverBoundTerminal(
        arguments: SpawnTerminalArguments,
        terminalId: EnvironmentTerminalRef,
        dispatchTicket: String,
    ): BoundTerminalRecoveryResult {
        val unknown = BoundTerminalRecoveryResult.UnknownOutcome(
            "Unknown outcome for bound terminal ${terminalId.value}; the command was not re-dispatched.",
        )
        val database = databaseProvider() ?: return unknown
        return when (val state = database.readDynamicTerminalState(terminalId)) {
            is DynamicTerminalEventState.Occurred -> {
                val exit = terminalExitBody(terminalId, state.payloadJson ?: return unknown)
                val snapshot = try {
                    snapshotTerminal(terminalId, arguments.maxOutputTokens, clock.now(), timedOut = false)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    remoteToolLogger.warn(failure) { "Retained output unavailable for ${terminalId.value}." }
                    null
                }
                val output = SpawnTerminalOutput(
                    chunkId = snapshot?.chunkId ?: nextRemoteChunkId(),
                    wallTimeSeconds = snapshot?.wallTimeSeconds ?: 0.0,
                    originalTokenCount = snapshot?.originalTokenCount ?: 0L,
                    output = snapshot?.output.orEmpty(),
                    terminalId = terminalId,
                    shell = snapshot?.shell ?: arguments.shell,
                    status = when (exit.status) {
                        StableTerminalExitedEvent.Status.Exited -> TerminalExecutionStatus.Exited
                        StableTerminalExitedEvent.Status.Killed -> TerminalExecutionStatus.Killed
                        StableTerminalExitedEvent.Status.Disconnected -> TerminalExecutionStatus.Disconnected
                    },
                    exitCode = exit.exitCode,
                    exitedEventId = DynamicEventId.Exited(terminalId).encode(),
                )
                BoundTerminalRecoveryResult.Exited(output)
            }
            is DynamicTerminalEventState.Running ->
                if (state.payload.dispatchTicket == dispatchTicket) BoundTerminalRecoveryResult.Running else unknown
            is DynamicTerminalEventState.Preparing -> {
                if (state.payload.dispatchTicket == dispatchTicket &&
                    terminalStoreProvider()?.freezePreparingTicket(terminalId, dispatchTicket) == true
                ) {
                    retireTerminalPreparingInPg(database, terminalId, dispatchTicket, "TERMINAL_RECOVERY_UNCLAIMED")
                }
                unknown
            }
            is DynamicTerminalEventState.Retired, null -> unknown
        }
    }

    override suspend fun snapshotTerminal(
        terminalId: EnvironmentTerminalRef,
        maxOutputTokens: Long,
        startedAt: Instant,
        timedOut: Boolean,
    ): SpawnTerminalOutput? {
        val store = terminalStoreProvider() ?: return null
        val (record, slice) = store.readOutput(terminalId, 0uL, UInt.MAX_VALUE) as? ReadTerminalResult.Chunk ?: return null
        val summary = record.summary
        val formatted = slice.renderedBytes().decodeToString().truncateSpawnTerminalOutputToTokenBudget(maxOutputTokens)
        val status = when (summary.lifecycle) {
            TerminalLifecycle.Running -> TerminalExecutionStatus.Running
            is TerminalLifecycle.Exited -> TerminalExecutionStatus.Exited
            TerminalLifecycle.Killed -> TerminalExecutionStatus.Killed
        }
        return SpawnTerminalOutput(
            chunkId = nextRemoteChunkId(),
            wallTimeSeconds = (clock.now() - startedAt).inWholeMilliseconds.coerceAtLeast(0L) / 1_000.0,
            exitCode = (summary.lifecycle as? TerminalLifecycle.Exited)?.exitCode,
            originalTokenCount = maxOf(formatted.originalTokenCount, ((slice.totalByteCount + 3uL) / 4uL).toLong()),
            output = formatted.text,
            terminalId = terminalId,
            status = status,
            timedOut = timedOut && status == TerminalExecutionStatus.Running,
            shell = summary.shell,
            exitedEventId = DynamicEventId.Exited(terminalId).encode(),
        )
    }

    override suspend fun disableExitNotification(terminalId: EnvironmentTerminalRef) {
        terminalStoreProvider()?.disableExitNotification(terminalId)
    }

    override fun close() = Unit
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
        val (boundEnvironmentId, boundCwd, boundGateway) = targetProvider()
        val requestedEnvironment = pending.diff.environmentId?.trim()?.takeIf(String::isNotEmpty)
        if (boundGateway == null) {
            val failureMessage = if (requestedEnvironment == null) {
                offlineGatewayFailureMessage(boundEnvironmentId)
            } else {
                "FAILED_NOT_DISPATCHED: EnvironmentConnectionHub is not attached or environment '$requestedEnvironment' is offline; " +
                    "command was NOT dispatched and no side effects occurred."
            }
            return failedPatch(pending, failureMessage)
        }

        val effectiveGateway: RemoteEnvironmentExecutionGateway
        val effectiveWorkdir: String
        if (requestedEnvironment == null) {
            effectiveGateway = boundGateway
            effectiveWorkdir = resolveRemoteSubpath(
                baseWorkdir = boundCwd,
                overrideWorkdir = pending.diff.workdir,
            )
        } else {
            val matched = when (val resolved = resolveRequestedPatchEnvironment(boundGateway.hub, requestedEnvironment)) {
                is PatchEnvironmentResolution.Failure -> return failedPatch(pending, resolved.message)
                is PatchEnvironmentResolution.Matched -> resolved.descriptor
            }
            if (matched.environmentId == boundEnvironmentId) {
                effectiveGateway = boundGateway
                effectiveWorkdir = resolveRemoteSubpath(
                    baseWorkdir = boundCwd,
                    overrideWorkdir = pending.diff.workdir,
                )
            } else {
                val overrideWorkdir = pending.diff.workdir?.trim()?.takeIf(String::isNotEmpty)
                effectiveWorkdir = if (overrideWorkdir != null) {
                    overrideWorkdir
                } else {
                    val relativePath = pending.diff.firstNonAbsolutePath(matched.osPlatform)
                    if (relativePath != null) {
                        return failedPatch(
                            pending,
                            "FAILED_NOT_DISPATCHED: Cross-environment apply_patch targeting '${matched.environmentId.value}' " +
                                "requires absolute file paths (got relative path '$relativePath'); " +
                                "command was NOT dispatched and no side effects occurred.",
                        )
                    }
                    "."
                }
                effectiveGateway = RemoteEnvironmentExecutionGateway(
                    hub = boundGateway.hub,
                    environmentId = matched.environmentId,
                    agentId = boundGateway.agentId,
                    invocationId = boundGateway.invocationId,
                )
            }
        }
        val result = effectiveGateway.applyPatch(
            EnvironmentOperation.ApplyPatch(
                workingDirectory = effectiveWorkdir,
                patch = pending.diff.patch,
            ),
        )
        return when (result) {
            is RemoteExecutionResult.Failure -> failedPatch(pending, result.agentFacingMessage)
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

    private fun failedPatch(pending: PendingPatch, reason: String): StablePatch =
        StablePatch(
            callId = pending.callId,
            itemId = pending.itemId,
            diff = pending.diff,
            result = StablePatchToolExecutionResult.Failure(reason),
        )
}

private sealed interface PatchEnvironmentResolution {
    data class Matched(val descriptor: EnvironmentDescriptor) : PatchEnvironmentResolution
    data class Failure(val message: String) : PatchEnvironmentResolution
}

private fun resolveRequestedPatchEnvironment(
    hub: EnvironmentConnectionHub,
    requested: String,
): PatchEnvironmentResolution {
    val query = normalizeOptionalEnvironmentDisplayName(requested)
        ?: return PatchEnvironmentResolution.Failure(
            "FAILED_NOT_DISPATCHED: Environment '$requested' is invalid; command was NOT dispatched and no side effects occurred.",
        )
    val all = hub.refreshEnvironments()
    all.firstOrNull { it.environmentId.value == query }?.let { exact ->
        return if (exact.status == EnvironmentStatus.Revoked) {
            PatchEnvironmentResolution.Failure(
                "FAILED_NOT_DISPATCHED: Environment '${exact.environmentId.value}' is revoked; command was NOT dispatched and no side effects occurred.",
            )
        } else {
            PatchEnvironmentResolution.Matched(exact)
        }
    }
    val active = all.filter { it.status != EnvironmentStatus.Revoked }
    val byDisplayName = active.filter {
        normalizeOptionalEnvironmentDisplayName(it.displayName)?.equals(query, ignoreCase = true) == true
    }
    if (byDisplayName.size == 1) return PatchEnvironmentResolution.Matched(byDisplayName.single())
    if (byDisplayName.size > 1) {
        return PatchEnvironmentResolution.Failure(
            "FAILED_NOT_DISPATCHED: Environment name '$query' is ambiguous; specify an exact environment ID; " +
                "command was NOT dispatched and no side effects occurred.",
        )
    }
    val byHostname = active.filter {
        normalizeOptionalEnvironmentDisplayName(it.hostname)?.equals(query, ignoreCase = true) == true
    }
    if (byHostname.size == 1) return PatchEnvironmentResolution.Matched(byHostname.single())
    if (byHostname.size > 1) {
        return PatchEnvironmentResolution.Failure(
            "FAILED_NOT_DISPATCHED: Environment hostname '$query' is ambiguous; specify an exact environment ID; " +
                "command was NOT dispatched and no side effects occurred.",
        )
    }
    val revokedMatch = all.any {
        it.status == EnvironmentStatus.Revoked && (
            normalizeOptionalEnvironmentDisplayName(it.displayName)?.equals(query, ignoreCase = true) == true ||
                normalizeOptionalEnvironmentDisplayName(it.hostname)?.equals(query, ignoreCase = true) == true
            )
    }
    val reason = if (revokedMatch) {
        "FAILED_NOT_DISPATCHED: Environment '$query' is revoked; command was NOT dispatched and no side effects occurred."
    } else {
        "FAILED_NOT_DISPATCHED: Unknown environment '$query'; command was NOT dispatched and no side effects occurred."
    }
    return PatchEnvironmentResolution.Failure(reason)
}

private fun Patch.firstNonAbsolutePath(platform: OsPlatform): String? {
    for (hunk in hunks) {
        if (!isAbsolutePathForPlatform(hunk.path, platform)) return hunk.path
        if (hunk is UpdateFileHunk) {
            val movePath = hunk.movePath
            if (movePath != null && !isAbsolutePathForPlatform(movePath, platform)) return movePath
        }
    }
    return null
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
    val result = gateway.readFileBytes(
        workingDirectory = workingDir,
        path = pending.arguments.path,
        maxBytes = PromptImages.MaxInputBytes,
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
                val rawBytes = result.value.bytes ?: when (val outcome = result.value.outcome) {
                    is FileReadOutcome.TooLarge ->
                        error("Media file '${outcome.stat.canonicalPath}' exceeds the ${PromptImages.MaxInputBytes}-byte limit.")
                    is FileReadOutcome.RevisionMismatch ->
                        error("Remote media file changed before it could be read.")
                    is FileReadOutcome.Completed -> error("Remote media body is missing.")
                }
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
    if (raw == "~" || raw.startsWith("~/") || (windows && raw.startsWith("~\\")) || isAbsolutePathForPlatform(raw, platform)) return raw
    if (requireAbsoluteOrHome) return null
    if (base.isEmpty()) return raw
    if (!isAbsolutePathForPlatform(base, platform) || '\u0000' in base) return null
    if (!windows) return "${base.trimEnd('/')}/$raw"
    // Avoid inheriting an unrelated drive's current working directory on the daemon.
    if (raw.getOrNull(1) == ':' || raw.firstOrNull() in listOf('/', '\\')) return null
    return "${base.trimEnd('/', '\\')}\\$raw"
}

private fun isAbsolutePathForPlatform(path: String, platform: OsPlatform): Boolean = when (platform) {
    OsPlatform.Windows ->
        path.startsWith("\\\\") || path.startsWith("//") ||
            (path.length >= 3 && path[0].isLetter() && path[1] == ':' && path[2] in "/\\")
    OsPlatform.Linux, OsPlatform.Macos -> path.startsWith("/")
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
