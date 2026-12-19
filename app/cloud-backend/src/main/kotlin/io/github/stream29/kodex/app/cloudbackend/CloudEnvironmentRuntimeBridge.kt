@file:OptIn(
    ExperimentalCoroutinesApi::class,
    kotlin.time.ExperimentalTime::class,
)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.acp.backend.AcpEnvironmentMount
import io.github.stream29.kodex.acp.backend.AcpLlmProvider
import io.github.stream29.kodex.acp.backend.DefaultAcpBridgeRegistry
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentcontext.contract.RemoteContextDocument
import io.github.stream29.kodex.agentcontext.contract.RemoteContextScan
import io.github.stream29.kodex.agentruntime.composition.KodexAgentDependencies
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.lookupRootAgentId
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.env.protocol.*
import io.github.stream29.kodex.environment.host.*
import io.github.stream29.kodex.eventbus.postgres.DynamicTerminalEventState
import io.github.stream29.kodex.eventbus.postgres.readDynamicTerminalState
import io.github.stream29.kodex.mcp.impl.RemoteStdioBinding
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import io.github.stream29.kodex.shell.ShellCatalogService
import io.github.stream29.kodex.terminal.TerminalShellPort
import io.github.stream29.kodex.terminal.TerminalStore
import io.github.stream29.kodex.tool.applypatch.createRemoteApplyPatchTool
import io.github.stream29.kodex.tool.contract.Tool
import io.github.stream29.kodex.tool.readmedia.createRemoteReadMediaTool
import io.github.stream29.kodex.tool.spawnterminal.*
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val KillTerminalTimeoutMillis: Long = 1_000L

private val remoteToolLogger = io.github.oshai.kotlinlogging.KotlinLogging.logger {}

internal class MountedEnvironmentHub(
    val hub: EnvironmentConnectionHub,
    private val fallbackBackendUrl: () -> String = { "" },
) : AcpEnvironmentMount {
    override val acp get() = hub.acp
    override val environments get() = hub.channel.inventory.environmentsFlow.value
    override fun backendUrl(): String = hub.backendUrlProvider().ifBlank(fallbackBackendUrl)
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
    private val hubState = MutableStateFlow(initialHub?.let { MountedEnvironmentHub(it) })
    internal val hubs: Flow<EnvironmentConnectionHub?> = hubState.map { it?.hub }.distinctUntilChanged()
    internal val stdio = RemoteStdioBinding(initialHub?.stdioMcp, ::formatRemoteCallFailureForAgent) {
        it.validateImagePayloadBudget()
    }

    internal fun attachDatabase(database: PostgresDatabase?) {
        attachedDatabase = database
    }

    internal fun currentDatabase(): PostgresDatabase? = attachedDatabase

    internal fun currentTerminalStore(): TerminalStore? = currentHub()?.terminalStore

    public fun attachHub(hub: EnvironmentConnectionHub): Unit = attachHub(hub) { "" }

    internal fun attachHub(hub: EnvironmentConnectionHub, fallbackBackendUrl: () -> String): Unit = synchronized(stdio) {
        stdio.mount(hub.stdioMcp)
        hubState.value = MountedEnvironmentHub(hub, fallbackBackendUrl)
    }

    public fun detachHub(hub: EnvironmentConnectionHub): Unit = synchronized(stdio) {
        if (currentHub() === hub) {
            hubState.value = null
            stdio.mount(null)
        }
    }

    internal fun currentHub(): EnvironmentConnectionHub? = currentMount()?.hub

    internal fun currentMount(): MountedEnvironmentHub? = hubState.value

    public suspend fun getEnvironments(): List<EnvironmentDescriptor> {
        val hub = currentHub() ?: return emptyList()
        return withContext(dispatcher) { hub.channel.inventory.list() }
    }

    public fun getEnvironmentsFlow(): Flow<List<EnvironmentDescriptor>> =
        hubs.flatMapLatest { hub ->
            hub?.channel?.inventory?.environmentsFlow ?: flowOf(emptyList())
        }.distinctUntilChanged()

    public suspend fun revokeEnvironment(environmentId: EnvironmentId): Boolean {
        val hub = currentHub() ?: return false
        return hub.channel.inventory.revoke(environmentId)
    }

    public suspend fun invokeEnvironmentHook(
        hook: io.github.stream29.kodex.rpc.models.NotificationHook,
        payloadJson: String,
    ) {
        val hub = currentHub() ?: return
        val gateway = EnvironmentFileSystem(
            hub = hub.channel,
            environmentId = EnvironmentId(hook.environmentId),
            agentId = null, // Never issue or inject AgentCli credentials for hooks.
        )
        val result = gateway.invokeHook(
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
        return hub.channel.inventory.rename(environmentId, displayName)
    }

    internal fun wrapDependencies(
        base: KodexAgentDependencies,
        acpBridgeRegistry: DefaultAcpBridgeRegistry,
        loadAgentPath: (suspend (AgentId) -> List<Int>)? = base.loadAgentPath,
        readAgentState: (suspend (AgentId) -> AgentState?)? = base.readAgentState,
        shellCatalog: ShellCatalogService? = null,
    ): KodexAgentDependencies = base.copy(
        loadAgentPath = loadAgentPath,
        readAgentState = readAgentState,
        availableShellsProvider = base.availableShellsProvider ?: shellCatalog?.let { repository ->
            { environmentId -> readAvailableShellNames(repository, environmentId) }
        },
        additionalToolSpecs = (base.additionalToolSpecs + SpawnTerminalTools.spec).distinct(),
        toolSetFactory = { storage, dependencies, invocationId ->
            base.toolSetFactory?.invoke(storage, dependencies, invocationId)
                ?: createRemoteToolSet(storage, invocationId, dependencies.clock)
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
    )

    internal fun createRemoteToolSet(
        storage: KodexAgentStorage,
        invocationId: String,
        clock: Clock,
    ): Pair<List<Tool>, SpawnTerminalClient> {
        val agentId = checkNotNull(storage.agentId) { "Remote execution requires a stored agent." }
        val workspaceStorage = storage as? PostgresAgentStorage
        suspend fun target(): Pair<RemoteWorkspaceTarget, TerminalShellPort?> {
            val workspace = workspaceStorage?.getWorkspace() ?: storage.getSettingsAt(storage.latestIndex()).cwd
            val id = EnvironmentId(workspace.environmentId)
            val hub = currentHub()
            val gateway = hub?.let { EnvironmentFileSystem(it.channel, id, agentId, invocationId) }
            return RemoteWorkspaceTarget(id, workspace.path, gateway) to hub?.let { TerminalShellPort(it.shellCatalog.resolver::lowerLaunch) }
        }
        val tools = listOf(createRemoteApplyPatchTool { target().first }, createRemoteReadMediaTool({ target().first }))
        return tools to RemoteSpawnTerminalClient(::target, ::currentTerminalStore, clock) {
            currentDatabase()?.terminalRecovery()
        }
    }

    internal suspend fun provideRemoteContext(
        agentId: AgentId,
        workspace: AgentCwd,
        sources: AgentContextSourceSettings,
    ): RemoteContextScan {
        val targetEnvId = EnvironmentId(workspace.environmentId)
        val cwd = workspace.path
        val hub = currentHub() ?: return RemoteContextScan.Offline(null, emptyList())
        val gateway = EnvironmentFileSystem(
            hub = hub.channel,
            environmentId = targetEnvId,
            agentId = agentId,
        )
        return when (
            val result = gateway.scanContext(
                EnvironmentOperation.ScanEnvironmentContext(
                    workingDirectory = cwd,
                    sources = sources,
                ),
            )
        ) {
            is RemoteExecutionResult.Success -> {
                val scan = result.value
                val qualifiedCwd = hub.channel.inventory.list().namedWorkspace(targetEnvId, cwd)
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

    private suspend fun offlineContext(boundId: EnvironmentId, cwd: String): RemoteContextScan.Offline {
        val environments = currentHub()?.channel?.inventory?.list().orEmpty()
        val online = environments.groupBy(EnvironmentDescriptor::displayName).values
            .mapNotNull { it.singleOrNull() }
            .filter {
                isCwdEnvironmentName(it.displayName) && it.status == EnvironmentStatus.Online &&
                    it.connectionGeneration != null
            }
            .map(EnvironmentDescriptor::displayName)
            .sorted()
        return RemoteContextScan.Offline(environments.namedWorkspace(boundId, cwd), online)
    }

    private fun List<EnvironmentDescriptor>.namedWorkspace(id: EnvironmentId, cwd: String): QualifiedCwd? =
        firstOrNull { it.environmentId == id }?.displayName
            ?.takeIf(::isCwdEnvironmentName)?.let { QualifiedCwd(it, cwd) }

}

internal suspend fun readAvailableShellNames(
    repository: ShellCatalogService,
    environmentId: String,
): List<String> {
    val parsedId = try {
        EnvironmentId(environmentId)
    } catch (_: IllegalArgumentException) {
        return emptyList()
    }
    return try {
        repository.availableNames(parsedId)
    } catch (rejected: BusinessRejected) {
        if (rejected.code == BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY) {
            return emptyList()
        }
        throw rejected
    }
}

internal fun RemoteCallState.canDegradeContextScan(): Boolean = when (this) {
    is RemoteCallState.FailedNotDispatched -> reason == NotDispatchedReason.EnvironmentOffline
    is RemoteCallState.FailedDisconnectedUnknownOutcome -> true
    else -> false
}

/** Retires only this Agent's running terminals on the previous environment. */
internal suspend fun EnvironmentConnectionHub.retireAgentEnvironment(agentId: AgentId, environmentId: EnvironmentId) {
    val store = checkNotNull(terminalStore) { "Terminal storage is unavailable." }
    val operations = terminalService(store)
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

private fun PostgresDatabase.terminalRecovery(): TerminalRecovery = TerminalRecovery(
    events = PostgresTerminalEvents(this, null),
    root = { owner -> suspendTransaction { lookupRootAgentId(owner) } },
    state = { ref ->
        when (val state = readDynamicTerminalState(ref)) {
            null -> null
            is DynamicTerminalEventState.Preparing -> BoundTerminalState.Preparing(state.payload.dispatchTicket, state.deadline)
            is DynamicTerminalEventState.Running -> BoundTerminalState.Running(state.payload.dispatchTicket)
            is DynamicTerminalEventState.Occurred -> state.payloadJson?.let { BoundTerminalState.Exited(terminalExitBody(ref, it)) }
                ?: BoundTerminalState.Retired
            is DynamicTerminalEventState.Retired -> BoundTerminalState.Retired
        }
    },
)
