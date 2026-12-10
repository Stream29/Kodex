package io.github.stream29.kodex.app.agent.contract

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.app.settings.contract.ExecutionUnavailableReason
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.CancellationException
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import kotlinx.io.files.Path

/**
 * Direct settings contract implemented by every stable settings owner.
 *
 * Field-specific commands must transform the latest complete snapshot so a
 * frontend cannot overwrite unrelated runtime-owned settings with an old copy.
 * Implementations receive their actual settings source, model catalog and write
 * dependency through their existing typed constructor/factory, not through a renderer
 * or Application service locator. Settings/models are borrowed observations.
 *
 * Persisted Agent commands capture their field baseline, validate the exact still-open
 * binding and use full-snapshot CAS; an unrelated-field conflict may be retried but a
 * changed edited field is rejected. A New Session owner can stage its own working location
 * and provider without modifying the shared defaults. Neither uses
 * the application settings queue.
 * Render settings from this observation or the stable Runtime Configuration child;
 * never keep another editable configuration authority in the parent renderer.
 */
public interface ExecutionSettingsEditor {
    public val models: StateFlow<List<ModelInfo>>
    public val providerCatalog: StateFlow<List<ProviderCatalogEntry>>
        get() = defaultAgentProviderCatalogState()

    /**
     * @throws CancellationException when the owner/binding is closed or the caller stops waiting.
     * @throws IllegalStateException when the edited baseline changed.
     * @throws Exception when the settings write fails; cancellation stops the caller's wait.
     */
    public suspend fun updateModel(model: OpenAiModelId): Unit

    /**
     * @throws CancellationException when the owner/binding is closed or the caller stops waiting.
     * @throws IllegalStateException when the edited baseline changed.
     * @throws Exception when the settings write fails; cancellation stops the caller's wait.
     */
    public suspend fun updateWorkingDirectory(workingDirectory: String): Unit

    /**
     * @throws CancellationException when the owner/binding is closed or the caller stops waiting.
     * @throws IllegalStateException when the edited baseline changed.
     * @throws Exception when the settings write fails; cancellation stops the caller's wait.
     */
    public suspend fun updateReasoningEffort(reasoningEffort: ReasoningEffort): Unit

    /**
     * @throws CancellationException when the owner/binding is closed or the caller stops waiting.
     * @throws IllegalStateException when the edited baseline changed.
     * @throws Exception when the settings write fails; cancellation stops the caller's wait.
     */
    public suspend fun updateServiceTier(serviceTier: ServiceTier): Unit

    /**
     * @throws CancellationException when the owner/binding is closed or the caller stops waiting.
     * @throws IllegalStateException when the edited baseline changed.
     * @throws Exception when the settings write fails; cancellation stops the caller's wait.
     */
    public suspend fun updateRequestUserInputMode(mode: RequestUserInputMode): Unit

    /**
     * Atomically updates the three fields selected by the runtime model menu.
     * Never split this into three writes.
     *
     * @throws CancellationException when the owner/binding is closed or the caller stops waiting.
     * @throws IllegalStateException when an edited baseline changed.
     * @throws Exception when the settings write fails; cancellation stops the caller's wait.
     */
    public suspend fun updateModelConfiguration(
        model: OpenAiModelId,
        reasoningEffort: ReasoningEffort,
        serviceTier: ServiceTier,
    ): Unit

    /**
     * Atomically updates the provider and model configuration selected by the runtime model menu.
     */
    public suspend fun updateModelConfiguration(
        providerId: String?,
        model: OpenAiModelId,
        reasoningEffort: ReasoningEffort,
        serviceTier: ServiceTier,
    ): Unit = updateModelConfiguration(model, reasoningEffort, serviceTier)
}

/** A persisted Agent's editor, backed by committed settings. */
public interface AgentSettingsViewModel : ExecutionSettingsEditor {
    public val settings: StateFlow<KodexAgentSettings>
}

/**
 * Frontend contract for one materialized Agent.
 *
 * Stable identity and mutable Agent-owned state are direct properties. Production
 * assembly uses the existing RPC factory
 * `createRpcAgentViewModel(binding, scope, models, reportUnhandledError)`: the exact
 * binding and model catalog are borrowed; scope owns the local Agent child;
 * reportUnhandledError uses the Application's local error Hook outlet. Those inputs
 * are not renderer inputs or spec dependencies, and close does not close the shared
 * services/catalog/parent scope.
 * This owner belongs to one live binding, not to the currently selected tab.
 *
 * Composer, History, History Index, Runtime Configuration and [requestUserInput]
 * are stable for this owner's lifetime and are borrowed by renderers.
 * Unmounting a page/sidebar/popup does not close them or cancel accepted work.
 * History Index's per-consumer read handles still require their own release.
 *
 * Render [state] from the backend's position query at [head], and [turnState] from
 * its independent runtime stream. Show one pending-steer preview and the exact [requestUserInput] child.
 * [tokenCount] null omits context usage. History context menus capture the real item,
 * index and generation. Ordinary asynchronous command failures use the Application
 * error reporter. Backend-notified run failures are not reported twice, and
 * cancellation is not an ordinary failure. Session inactivity restores observations,
 * never replays accepted writes or creates.
 *
 * Runtime activity is exactly `turnState != TurnState.NotActive`. It is not inferred
 * from the durable phase, queued controls, or stream content. Visual predicates do
 * not substitute for backend admission.
 */
public interface AgentViewModel :
    AgentSettingsViewModel,
    AutoCloseable {
    public val composer: ComposerViewModel
    public val history: AgentHistoryViewModel
    public val historyIndex: HistoryIndexViewModel
    /** Stable configuration child bound to this exact Agent, closed with it; not the selected tab. */
    public val runtimeConfiguration: RuntimeConfigurationViewModel
    public val requestUserInput: RequestUserInputViewModel
    public val shellSessions: AgentShellSessionRegistry

    /** The backend's eight-state projection, not a phase inferred from frontend history or streaming. */
    public val state: StateFlow<AgentStateSnapshot>
    public val turnState: StateFlow<TurnState>
    /** The same atomic head drives history and index invalidation at a RevertClock change. */
    public val head: StateFlow<TimelineHead>
    public val tokenCount: StateFlow<Long?>
    /** Latest persisted [LlmRequestMeta], preserving context window size for both Responses and ACP. */
    public val llmRequestMeta: StateFlow<LlmRequestMeta?>
        get() = defaultAgentLlmRequestMetaState()
    /** Non-null when this session's bound Provider or ACP client config was deleted or disabled. */
    public val executionUnavailable: StateFlow<ExecutionUnavailableReason?>
        get() = defaultAgentExecutionUnavailableState()
    /** Live ACP configuration options reported by the active ACP bridge, when `runner is Acp`. */
    public val acpConfigOptions: StateFlow<List<AcpConfigOption>>
        get() = defaultAgentAcpConfigOptionsState()
    /** Latest completed response in this Agent's visible history, if measured. */
    public val latestResponseTpsSample: StateFlow<ResponseTpsSample?> get() = noResponseTpsSample
    public val pendingSteer: StateFlow<List<AgentCommit.Steerable>>
    public val historyAction: StateFlow<AgentHistoryActionState>
    /** Borrow the feedback of the binding's [AgentTimelineControls], not another renderer-owned tracker. */
    public val timelineControlFeedback: StateFlow<AgentTimelineControlFeedback?>
    public val lifecycle: StateFlow<AgentLifecycleState>
    /** Non-ready values retain the last view and draft, but cannot authorize core commands. */
    public val coreSync: StateFlow<AgentCoreSyncState> get() = defaultAgentCoreSyncState()
    /** Daemon binding of this Agent's root Session, or empty until loaded. */
    public val environmentId: StateFlow<String>
        get() = defaultAgentEnvironmentIdState()
    /** Live status snapshot for [environmentId] when present in the Backend's environment inventory. */
    public val environment: StateFlow<EnvironmentDescriptor?>
        get() = defaultAgentEnvironmentDescriptorState()
    /** Atomic `(environmentId, workingDirectory)` snapshot when backed by a workspace-aware store. */
    public val workspace: StateFlow<AgentCwd?>
        get() = defaultAgentWorkspaceState()
    /** Frontend-only workspace awaiting an explicit provider; [workspace] remains committed. */
    public val pendingWorkspace: StateFlow<AgentCwd?>
        get() = defaultAgentWorkspaceState()
    /** Synchronization state of background workspace reads and change notifications. */
    public val workspaceSyncState: StateFlow<AgentWorkspaceSyncState>
        get() = defaultAgentWorkspaceSyncState()

    /**
     * Requests manual recovery of background workspace synchronization for this exact Agent binding.
     *
     * Coalesces concurrent recovery attempts, reopens a stopped workspace change subscription when
     * needed, and never replays workspace writes.
     */
    public fun retryWorkspaceSync(): Unit = Unit

    /**
     * Atomically updates workspace environment and directory when supported by the backend, or delegates
     * same-environment path updates to [updateWorkingDirectory].
     * An incompatible ACP move may be staged locally until a provider is selected.
     *
     * Rejects edits while [workspaceSyncState] is not [AgentWorkspaceSyncState.Synced] so an
     * unconfirmed workspace snapshot is never used as a write baseline.
     *
     * @throws IllegalStateException when [workspaceSyncState] is not [AgentWorkspaceSyncState.Synced].
     */
    public suspend fun updateWorkspace(
        expectedEnvironmentId: String,
        expectedWorkingDirectory: String,
        targetEnvironmentId: String,
        targetWorkingDirectory: String,
    ): AgentCwd {
        check(workspaceSyncState.value is AgentWorkspaceSyncState.Synced) {
            "Workspace is unsynced. Retry workspace sync before changing the working directory."
        }
        require(targetEnvironmentId == expectedEnvironmentId) {
            "Cross-environment workspace updates are not supported by this Agent view."
        }
        updateWorkingDirectory(targetWorkingDirectory)
        return AgentCwd(targetEnvironmentId, targetWorkingDirectory)
    }

    /**
     * Atomically reconfigures the working location and provider in place.
     */
    public suspend fun reconfigureExecution(
        targetCwd: AgentCwd,
        targetProviderConfig: AgentProviderConfig,
    ): KodexAgentSettings = throw UnsupportedOperationException(
        "Execution reconfiguration is not supported by this Agent view.",
    )

    /** Sets one live ACP config option (`A40`) on an active ACP session. */
    public suspend fun setAcpConfigOption(
        configId: String,
        value: String,
    ): Unit = throw UnsupportedOperationException(
        "ACP config options are not supported by this Agent view.",
    )

    /**
     * Submits content to this exact Agent address; accepted append is not replayed on recovery.
     *
     * @throws CancellationException when this owner/binding is closed or the caller stops waiting.
     * @throws Exception when append/steer fails; caller cancellation stops waiting.
     */
    public suspend fun submit(content: List<ContentItem>): Unit

    /**
     * Starts waiting for a backend-owned continuation; closing this view only cancels the wait.
     * Closed owners ignore the intent; an inactive binding does not retarget another Agent.
     * Ordinary failures use the Application error reporter unless the backend already
     * offered their Stop notification. Cancellation is not reported as an operation failure.
     * @throws CancellationException when the captured binding is already closed at admission.
     */
    public fun resume(): Unit

    /**
     * Explicit Stop for this Agent; backend admission remains authoritative. Reports ordinary failures.
     * Closed owners ignore the intent rather than stopping another binding.
     * @throws CancellationException when the captured binding is already closed at admission.
     */
    public fun cancel(): Unit

    /**
     * Enqueues ClearPending via [AgentTimelineControls]; 202 does not establish an effect.
     * Closed owners ignore the intent.
     * @throws CancellationException when the captured binding is already closed at admission.
     */
    public fun clearPending(): Unit

    /**
     * Enqueues Compact via [AgentTimelineControls]; 202 does not establish an effect.
     * Closed owners ignore the intent.
     * @throws CancellationException when the captured binding is already closed at admission.
     */
    public fun forceCompact(): Unit

    /**
     * Updates only the Agent name on the latest persisted settings snapshot.
     *
     * @throws IllegalArgumentException when [name] is blank.
     * @throws CancellationException when this owner/binding is closed or the caller stops waiting.
     * @throws IllegalStateException when the edited baseline changed.
     * @throws Exception when the settings write fails.
     */
    public suspend fun rename(name: String): Unit

    /**
     * Opens an Agent-owned confirmation for an exclusive storage boundary.
     *
     * @throws CancellationException when this owner/binding is closed.
     * @throws IllegalStateException when running/history state forbids editing or request ids are exhausted.
     * @throws CacheNonceMismatch when [expectedGeneration] is stale.
     * @throws IllegalArgumentException when [untilExclusive] fails to preserve initialization or exceeds latest + 1.
     */
    public fun requestHistoryRevert(untilExclusive: Int, expectedGeneration: Long): Long

    /**
     * Copies this exact Agent's history through the exclusive boundary into a new
     * independent Session. Returns the new Session ID without navigating.
     * [expectedGeneration] is the backend cache nonce captured with the boundary.
     * A stale binding or nonce is rejected, never refreshed and retried.
     */
    public suspend fun forkHistory(untilExclusive: Int, expectedGeneration: Long): AgentId

    /**
     * Requests removal of records at or after [untilExclusive], without asking for confirmation.
     * The boundary must preserve initialization (index zero), but need not name a history row.
     * Rejects a stale [expectedGeneration], an unavailable Agent, or an out-of-range boundary.
     *
     * Returns only after [AgentTimelineControls] observes the new RevertClock, not on HTTP 202.
     * Revert and edit can refill the captured draft only after this returns. History and the
     * index discard the old generation from [head], not in response to command admission.
     * A matching TurnError or an unknown outcome throws; neither should change the draft.
     * Cancelling the caller stops its wait, not the Agent-owned reconciliation or backend revert.
     *
     * @throws CancellationException when this owner/binding is closed or the caller stops waiting.
     * @throws CacheNonceMismatch when [expectedGeneration] no longer matches the stored history.
     * @throws Exception when backend boundary/generation/admission validation or the revert fails.
     */
    public suspend fun revertHistory(untilExclusive: Int, expectedGeneration: Long): Unit

    /** Dismisses only the matching pending request; a stale request id does nothing. */
    public fun dismissHistoryRevert(requestId: Long): Unit

    /**
     * Accepts the exact still-pending revert request.
     *
     * The accepted operation executes in this ViewModel's lifetime and this
     * command returns after that ownership transfer. A missing/stale request is rejected
     * without consuming a different request; rejection and ordinary execution failures
     * use the Application error reporter. A closed owner does not start another operation.
     */
    public fun confirmHistoryRevert(requestId: Long): Unit

    /**
     * Idempotently stops local observations/waits and closes owned children.
     * Does not issue Stop, close the shared RPC client or release the backend/Home owner.
     */
    override fun close(): Unit
}

private val noResponseTpsSample = MutableStateFlow<ResponseTpsSample?>(null).asStateFlow()
