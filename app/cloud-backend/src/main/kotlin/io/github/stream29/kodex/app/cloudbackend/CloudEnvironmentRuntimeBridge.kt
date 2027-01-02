@file:OptIn(
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
    kotlin.time.ExperimentalTime::class,
)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.acp.backend.AcpEnvironmentMount
import io.github.stream29.kodex.agentcontext.contract.AgentContextCustomSource
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentcontext.contract.RemoteContextDocument
import io.github.stream29.kodex.agentruntime.composition.BoundTerminalReadOnlyState
import io.github.stream29.kodex.agentruntime.composition.WorkspaceMount
import io.github.stream29.kodex.agentruntime.composition.WorkspaceOwner
import io.github.stream29.kodex.agentruntime.composition.WorkspaceScan
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.lookupRootAgentId
import io.github.stream29.kodex.shell.ShellRejected
import io.github.stream29.kodex.shell.ShellRejectionReason
import io.github.stream29.kodex.env.protocol.*
import io.github.stream29.kodex.environment.host.*
import io.github.stream29.kodex.app.backend.persistence.RedisEnvironmentTerminalStore
import io.github.stream29.kodex.app.backend.persistence.TerminalTicketReadOutcome
import io.github.stream29.kodex.eventbus.contract.DynamicEventBody
import io.github.stream29.kodex.eventbus.contract.DynamicEventId
import io.github.stream29.kodex.eventbus.contract.encode
import io.github.stream29.kodex.eventbus.postgres.PostgresEventLedger
import io.github.stream29.kodex.environment.host.protectEnvironmentDiagnostic
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.identity.currentUserOrNull
import io.github.stream29.kodex.mcp.cloud.RemoteStdioBinding
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import io.github.stream29.kodex.shell.ShellCatalogService
import io.github.stream29.kodex.terminal.TerminalShellPort
import io.github.stream29.kodex.terminal.TerminalStore
import io.github.stream29.kodex.terminal.TerminalTicketFreezeOutcome
import io.github.stream29.kodex.tool.applypatch.backend.createRemoteApplyPatchTool
import io.github.stream29.kodex.tool.contract.Tool
import io.github.stream29.kodex.tool.readmedia.createRemoteReadMediaTool
import io.github.stream29.kodex.tool.spawnterminal.*
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val KillTerminalTimeoutMillis: Long = 1_000L

internal class MountedEnvironmentHub(
    val hub: EnvironmentConnectionHub,
    private val fallbackBackendUrl: () -> String = { "" },
    private val mountState: StateFlow<MountedEnvironmentHub?>? = null,
) : AcpEnvironmentMount, WorkspaceMount {
    override val acp get() = hub.acp
    override val environments get() = currentUserOrNull()?.let(hub.channel.inventory::snapshot).orEmpty()
    override fun backendUrl(): String = hub.backendUrlProvider().ifBlank(fallbackBackendUrl)

    override val channelIdentity: Any get() = hub.channel
    override val accepting: Boolean
        get() = (mountState == null || mountState.value === this) && hub.channel.isAcceptingConnections

    override fun changes(environmentId: String): Flow<Unit> {
        val target = hub.channel.inventory.observe(currentUser())
            .map { descriptors ->
                descriptors.firstOrNull { it.environmentId.value == environmentId }
                    ?.let { it.status to it.connectionGeneration }
            }
            .distinctUntilChanged()
        // The first wake follows subscription to both StateFlows, not a pre-subscription read.
        return combineTransform(target, mountState ?: flowOf(this)) { _, _ -> emit(Unit) }
    }

    override suspend fun lookup(environmentId: String): WorkspaceOwner? {
        val parsedId = try {
            EnvironmentId(environmentId)
        } catch (_: IllegalArgumentException) {
            return null
        }
        val descriptor = hub.channel.inventory.bindEnvironment(currentUser(), parsedId) ?: return null
        if (descriptor.status == EnvironmentStatus.Revoked) return null
        return WorkspaceOwner(
            generation = descriptor.connectionGeneration?.value,
            displayName = descriptor.displayName.trim().takeIf(String::isNotEmpty)?.protectEnvironmentDiagnostic(),
        )
    }

    override suspend fun scan(
        agentId: AgentId,
        cwd: AgentCwd,
        sources: AgentContextSourceSettings,
        expectedGeneration: Long?,
        customRootIndices: List<Int>,
        environmentName: String?,
    ): WorkspaceScan {
        require(customRootIndices.isEmpty() || customRootIndices.size == sources.customSources.size) {
            "customRootIndices must match sources.customSources when provided."
        }
        require(customRootIndices.all { it >= 0 }) {
            "customRootIndices must be non-negative."
        }
        return executeContextScan(
            agentId = agentId,
            environmentId = cwd.environmentId,
            workingDirectory = cwd.path,
            sources = sources,
            customRootIndices = customRootIndices,
            expectedGeneration = expectedGeneration,
            environmentName = environmentName,
        )
    }

    override suspend fun scanCustomRoots(
        agentId: AgentId,
        environmentId: String,
        customSources: List<AgentContextCustomSource>,
        customRootIndices: List<Int>,
        expectedGeneration: Long?,
        environmentName: String?,
    ): WorkspaceScan {
        require(customSources.isNotEmpty()) {
            "Custom-roots-only scan requires at least one custom source."
        }
        require(customSources.size == customRootIndices.size) {
            "customRootIndices must match customSources."
        }
        require(customRootIndices.all { it >= 0 }) {
            "customRootIndices must be non-negative."
        }
        require(customSources.all(AgentContextCustomSource::enabled)) {
            "Custom-roots-only scan sources must all be enabled."
        }
        return executeContextScan(
            agentId = agentId,
            environmentId = environmentId,
            workingDirectory = null,
            sources = AgentContextSourceSettings(
                agentsHomeEnabled = false,
                kodexHomeEnabled = false,
                codexHomeEnabled = false,
                gitRootEnabled = false,
                workingDirectoryEnabled = false,
                customSources = customSources,
            ),
            customRootIndices = customRootIndices,
            expectedGeneration = expectedGeneration,
            environmentName = environmentName,
        )
    }

    private suspend fun executeContextScan(
        agentId: AgentId,
        environmentId: String,
        workingDirectory: String?,
        sources: AgentContextSourceSettings,
        customRootIndices: List<Int>,
        expectedGeneration: Long?,
        environmentName: String?,
    ): WorkspaceScan {
        val targetEnvId = EnvironmentId(environmentId)
        val gateway = EnvironmentFileSystem(
            hub = hub.channel,
            environmentId = targetEnvId,
            agentId = agentId,
        )
        val customOnly = workingDirectory == null
        return when (
            val result = gateway.scanContext(
                EnvironmentOperation.ScanEnvironmentContext(
                    workingDirectory = workingDirectory,
                    sources = sources,
                ),
                expectedGeneration = expectedGeneration?.let(::ConnectionGeneration),
            )
        ) {
            is RemoteExecutionResult.Success -> {
                val scan = result.value
                check(customOnly == (scan.canonicalWorkingDirectory == null)) {
                    "Invalid context scan: response mode did not match the request."
                }
                check((scan.canonicalWorkingDirectory == null) == (scan.workingDirectoryStatus == null)) {
                    "Invalid context scan: workingDirectoryStatus did not match canonicalWorkingDirectory."
                }
                if (!customOnly && scan.workingDirectoryStatus == ContextWorkingDirectoryStatus.MissingOrNotDirectory) {
                    check(scan.files.all { it.scope == "user" }) {
                        "Invalid context scan: project documents returned for an unavailable working directory."
                    }
                }
                WorkspaceScan(
                    documents = scan.files.map { file ->
                        val localIndex = file.customRootIndex
                        val globalIndex = if (localIndex == null) {
                            check(!customOnly) {
                                "Invalid context scan: custom-roots-only response omitted customRootIndex."
                            }
                            null
                        } else {
                            check(
                                file.scope == "user" &&
                                    localIndex in customRootIndices.indices &&
                                    sources.customSources[localIndex].enabled,
                            ) {
                                "Invalid context scan: customRootIndex=$localIndex does not match an enabled request root."
                            }
                            customRootIndices[localIndex]
                        }
                        RemoteContextDocument(
                            path = file.path,
                            scope = file.scope,
                            kind = file.kind,
                            content = file.content,
                            environmentId = targetEnvId.value,
                            environmentName = environmentName,
                            customRootIndex = globalIndex,
                        )
                    },
                    truncated = scan.truncated,
                )
            }
            is RemoteExecutionResult.Failure -> {
                val message = "Failed to scan remote context on environment '${targetEnvId.value}': ${result.agentFacingMessage}"
                when (val state = result.state) {
                    is RemoteCallState.FailedNotDispatched -> if (state.reason == NotDispatchedReason.EnvironmentOffline) {
                        WorkspaceScan(documents = null, offlineBeforeDispatch = true, truncated = true)
                    } else {
                        throw IllegalStateException(message)
                    }
                    is RemoteCallState.FailedDisconnectedUnknownOutcome ->
                        WorkspaceScan(documents = null, offlineBeforeDispatch = false, truncated = true)
                    else -> throw IllegalStateException(message)
                }
            }
        }
    }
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
    private val hubState = MutableStateFlow<MountedEnvironmentHub?>(null)
    internal val hubs: Flow<EnvironmentConnectionHub?> = hubState.map { it?.hub }.distinctUntilChanged()
    internal val stdio = RemoteStdioBinding(initialHub?.stdioMcp, ::formatRemoteCallFailureForAgent)

    init {
        initialHub?.let { hub ->
            hubState.value = MountedEnvironmentHub(hub, mountState = hubState)
        }
    }

    internal fun attachDatabase(database: PostgresDatabase?) {
        attachedDatabase = database
    }

    internal fun currentDatabase(): PostgresDatabase? = attachedDatabase

    internal fun currentTerminalStore(): TerminalStore? = currentHub()?.terminalStore

    public fun attachHub(hub: EnvironmentConnectionHub): Unit = attachHub(hub) { "" }

    internal fun attachHub(hub: EnvironmentConnectionHub, fallbackBackendUrl: () -> String): Unit = synchronized(stdio) {
        stdio.mount(hub.stdioMcp)
        hubState.value = MountedEnvironmentHub(hub, fallbackBackendUrl, mountState = hubState)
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
        return withContext(dispatcher) { hub.channel.inventory.list(currentUser()) }
    }

    public fun getEnvironmentsFlow(): Flow<List<EnvironmentDescriptor>> =
        hubs.flatMapLatest { hub ->
            hub?.channel?.inventory?.observe(currentUser()) ?: flowOf(emptyList())
        }.distinctUntilChanged()

    /** Infrastructure reconciliation only. Client subscriptions use getEnvironmentsFlow. */
    internal fun runtimeEnvironmentsFlow(): Flow<List<EnvironmentDescriptor>> =
        hubs.flatMapLatest { hub ->
            hub?.channel?.inventory?.runtimeEnvironments ?: flowOf(emptyList())
        }.distinctUntilChanged()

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
            val gateway = hub?.takeIf { it.channel.inventory.bindEnvironment(currentUser(), id) != null }
                ?.let { EnvironmentFileSystem(it.channel, id, agentId, invocationId) }
            return RemoteWorkspaceTarget(id, workspace.path, gateway) to hub?.let { TerminalShellPort(it.shellCatalog.resolver::lowerLaunch) }
        }
        val tools = listOf(createRemoteApplyPatchTool { target().first }, createRemoteReadMediaTool({ target().first }))
        val remoteClient = RemoteSpawnTerminalClient(::target, ::currentTerminalStore, clock) {
            val database = currentDatabase()
            val store = currentTerminalStore() as? RedisEnvironmentTerminalStore
            if (database != null && store != null) database.terminalRecovery(store) else null
        }
        // Cloud persists `arguments.notifyOnExit` during ticket claim, and runtime settlement
        // only invokes `disableExitNotification` for `notifyOnExit = false` awaits; skip the redundant
        // Redis Lua round-trip here while keeping `RemoteSpawnTerminalClient.disableExitNotification`
        // intact for direct callers.
        val runtimeClient = object : BoundTerminalObservingClient by remoteClient {
            override suspend fun disableExitNotification(terminalId: ScriptRunRef) = Unit
        }
        return tools to runtimeClient
    }

    internal fun cwdEnvironmentName(environmentId: String): String =
        resolveAgentCwdPrefix(currentMount()?.environments.orEmpty(), environmentId)

    /**
     * Side-effect-free read-only reconciliation for a bound `(ref, dispatchTicket)` pair:
     * PG exit -> pure-read Redis ticket inspection -> PG re-read.
     *
     * Never invokes [RedisEnvironmentTerminalStore.freezePreparingTicket], never writes Redis or
     * refreshes the 24h freeze TTL, and never dispatches or drains terminals.
     */
    public suspend fun inspectBoundTerminal(
        ref: ScriptRunRef,
        dispatchTicket: String,
    ): BoundTerminalReadOnlyState {
        require(dispatchTicket.isNotBlank()) { "dispatchTicket must not be blank." }
        val database = currentDatabase()
        val store = currentTerminalStore() as? RedisEnvironmentTerminalStore
        if (database == null || store == null) {
            return BoundTerminalReadOnlyState.Unavailable(
                "Terminal read-only reconciliation storage is unavailable for ${ref.value}.",
            )
        }
        return database.inspectBoundTerminalReadOnly(store, ref, dispatchTicket)
    }

    /**
     * T's mutating freeze adjudication path (`PG exit -> Redis freezePreparingTicket -> PG re-read`).
     * Returns `null` when database or Redis terminal storage is unattached.
     */
    internal suspend fun adjudicateBoundTerminal(
        ref: ScriptRunRef,
        dispatchTicket: String,
    ): BoundTerminalState? {
        require(dispatchTicket.isNotBlank()) { "dispatchTicket must not be blank." }
        val database = currentDatabase() ?: return null
        val store = currentTerminalStore() as? RedisEnvironmentTerminalStore ?: return null
        return database.adjudicateBoundTerminalWithFreeze(store, ref, dispatchTicket)
    }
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
    } catch (rejected: ShellRejected) {
        if (rejected.reason == ShellRejectionReason.EnvironmentMissingOrRevoked) {
            return emptyList()
        }
        throw rejected
    }
}

/** Retires only this Agent's running terminals on the previous environment. */
internal suspend fun EnvironmentConnectionHub.retireAgentEnvironment(agentId: AgentId, environmentId: EnvironmentId) {
    val store = checkNotNull(terminalStore) { "Terminal storage is unavailable." }
    store.retireAgentTerminals(agentId, environmentId) { ref ->
        withTimeoutOrNull(KillTerminalTimeoutMillis) { dispatchTerminalKill(environmentId, ref, agentId) }
    }
}

private suspend fun PostgresDatabase.readTerminalExit(ref: ScriptRunRef): DynamicEventBody.ScriptRunExited? =
    suspendTransaction {
        val eventId = DynamicEventId.Exited(ref).encode()
        (PostgresEventLedger(this).readOccurred(listOf(eventId))[eventId]?.payload?.body as? DynamicEventBody.ScriptRunExited)
            ?.takeIf { it.terminalId == ref }
    }

private suspend fun PostgresDatabase.inspectBoundTerminalReadOnly(
    store: RedisEnvironmentTerminalStore,
    ref: ScriptRunRef,
    dispatchTicket: String,
): BoundTerminalReadOnlyState = try {
    val initialExit = readTerminalExit(ref)
    if (initialExit != null) {
        BoundTerminalReadOnlyState.Exited(initialExit)
    } else {
        val outcome = store.inspectDispatchTicket(ref, dispatchTicket)
        if (outcome == TerminalTicketReadOutcome.ForeignTicket) {
            BoundTerminalReadOnlyState.ForeignTicket
        } else {
            val committedExit = readTerminalExit(ref)
            if (committedExit != null) {
                BoundTerminalReadOnlyState.Exited(committedExit)
            } else {
                when (outcome) {
                    TerminalTicketReadOutcome.Frozen -> BoundTerminalReadOnlyState.Frozen
                    TerminalTicketReadOutcome.Dispatching -> BoundTerminalReadOnlyState.Dispatching(dispatchTicket)
                    TerminalTicketReadOutcome.TerminatedPendingAck -> BoundTerminalReadOnlyState.TerminatedPendingAck
                    TerminalTicketReadOutcome.ForeignTicket -> BoundTerminalReadOnlyState.ForeignTicket
                    TerminalTicketReadOutcome.MissingEvidence -> BoundTerminalReadOnlyState.MissingEvidence
                }
            }
        }
    }
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    BoundTerminalReadOnlyState.Unavailable(
        "Terminal read-only reconciliation failed for ${ref.value}; retaining pending binding.",
    )
}

private suspend fun PostgresDatabase.adjudicateBoundTerminalWithFreeze(
    store: RedisEnvironmentTerminalStore,
    ref: ScriptRunRef,
    dispatchTicket: String,
): BoundTerminalState {
    val initialExit = readTerminalExit(ref)
    if (initialExit != null) return BoundTerminalState.Exited(initialExit)
    val outcome = store.freezePreparingTicket(ref, dispatchTicket)
    if (outcome == TerminalTicketFreezeOutcome.ForeignTicket) return BoundTerminalState.ForeignTicket
    val committedExit = readTerminalExit(ref)
    if (committedExit != null) return BoundTerminalState.Exited(committedExit)
    return when (outcome) {
        TerminalTicketFreezeOutcome.Frozen -> BoundTerminalState.Frozen
        TerminalTicketFreezeOutcome.Dispatching -> BoundTerminalState.Running(dispatchTicket)
        TerminalTicketFreezeOutcome.TerminatedPendingAck -> BoundTerminalState.TerminatedPendingAck
        TerminalTicketFreezeOutcome.ForeignTicket -> BoundTerminalState.ForeignTicket
    }
}

private fun PostgresDatabase.terminalRecovery(store: RedisEnvironmentTerminalStore): TerminalRecovery = TerminalRecovery(
    root = { owner -> suspendTransaction { lookupRootAgentId(owner) } },
    adjudicate = { ref, dispatchTicket -> adjudicateBoundTerminalWithFreeze(store, ref, dispatchTicket) },
)
