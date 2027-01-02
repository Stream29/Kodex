package io.github.stream29.kodex.agentruntime.composition

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd

import io.github.stream29.kodex.agentcontext.contract.AgentContextCustomSource
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentcontext.contract.RemoteContextDocument
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.eventbus.contract.DynamicEventBody
import io.github.stream29.kodex.provider.llm.LlmProvider
import io.github.stream29.kodex.tool.contract.Tool
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalClient
import kotlinx.coroutines.flow.Flow
import kotlin.time.Clock

/** Evidence for a single ticket. Frozen prevents future dispatch but says nothing about past execution. */
public sealed interface BoundTerminalReadOnlyState {
    public data class Exited(public val exit: DynamicEventBody.ScriptRunExited) : BoundTerminalReadOnlyState
    public data class Dispatching(public val ticket: String) : BoundTerminalReadOnlyState
    public data object TerminatedPendingAck : BoundTerminalReadOnlyState
    public data object Frozen : BoundTerminalReadOnlyState
    public data object ForeignTicket : BoundTerminalReadOnlyState
    public data object MissingEvidence : BoundTerminalReadOnlyState
    public data class Unavailable(public val reason: String) : BoundTerminalReadOnlyState
}

/** Read the durable exit and ticket without freezing, dispatching or extending its lifetime. */
public fun interface BoundTerminalInspector {
    public suspend fun inspect(ref: ScriptRunRef, dispatchTicket: String): BoundTerminalReadOnlyState
}

/**
 * Capabilities supplied by the host to compose an Agent runtime.
 * The runtime borrows shared services; their application owner closes them
 * after its Sessions and Workers have stopped.
 */
public data class KodexAgentDependencies(
    public val llm: LlmProvider,
    public val inspectBoundTerminal: BoundTerminalInspector,
    /**
     * Built-in context source flags bound when this runtime is constructed.
     * Keep [AgentContextSourceSettings.customSources] empty when [customContextRoots] carries
     * environment-qualified roots; callers must not mutate either list in place.
     */
    public val contextSources: AgentContextSourceSettings,
    public val clock: Clock = Clock.System,
    public val turnStore: TurnStore? = null,
    public val toolSetFactory: ((storage: KodexAgentStorage, dependencies: KodexAgentDependencies, invocationId: String) -> Pair<List<Tool>, SpawnTerminalClient>?)? = null,
    public val cwdEnvironmentName: (environmentId: String) -> String,
    /** Ancestors from root to direct parent, excluding the caller. Only roots return an empty list. */
    public val loadAgentPath: suspend (AgentId) -> List<AgentId>,
    public val remoteContextProvider: (suspend (agentId: AgentId, cwd: AgentCwd, sources: AgentContextSourceSettings) -> List<RemoteContextDocument>?)? = null,
    /** Reads the current durable position of a root or child without opening its runtime. */
    public val readAgentState: (suspend (AgentId) -> AgentState?)? = null,
    /** Reads the currently available shell names for a bound environment without triggering daemon RPCs. */
    public val availableShellsProvider: (suspend (environmentId: String) -> List<String>)? = null,
    public val workspaceMount: (() -> WorkspaceMount?)? = null,
    /** Ordered environment-qualified custom context roots captured from the same settings snapshot as [contextSources]. */
    public val customContextRoots: List<AgentCwd> = emptyList(),
)

/** Host-provided mounted workspace used by the runtime to observe and scan remote environments. */
public interface WorkspaceMount {
    public val channelIdentity: Any
    public val accepting: Boolean
    public fun changes(environmentId: String): Flow<Unit>
    public suspend fun lookup(environmentId: String): WorkspaceOwner?
    public suspend fun scan(
        agentId: AgentId,
        cwd: AgentCwd,
        sources: AgentContextSourceSettings,
        expectedGeneration: Long?,
        customRootIndices: List<Int> = emptyList(),
        environmentName: String? = null,
    ): WorkspaceScan
    public suspend fun scanCustomRoots(
        agentId: AgentId,
        environmentId: String,
        customSources: List<AgentContextCustomSource>,
        customRootIndices: List<Int>,
        expectedGeneration: Long?,
        environmentName: String? = null,
    ): WorkspaceScan
}

/**
 * The current owner of a registered environment. A registered but offline environment has a null
 * [generation]; unknown and revoked environments are absent.
 */
public data class WorkspaceOwner(
    public val generation: Long?,
    public val displayName: String?,
)

/**
 * Result of a workspace scan. [documents] is null when the scan degraded, including a disconnect
 * with unknown outcome; [offlineBeforeDispatch] marks the explicit unsent offline outcome.
 */
public data class WorkspaceScan(
    public val documents: List<RemoteContextDocument>?,
    public val offlineBeforeDispatch: Boolean = false,
    public val truncated: Boolean = false,
)
