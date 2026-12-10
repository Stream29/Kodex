package io.github.stream29.kodex.app.settings.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.configurationPendingLabel
import io.github.stream29.kodex.app.sessionrename.contract.SessionRenameViewModel
import io.github.stream29.kodex.app.workingdirectory.contract.WorkingDirectoryViewModel
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRequest
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRejection
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow

/**
 * Source identity and polymorphic settings projection for one captured Session,
 * before joining provider catalogs and ACP client inventories.
 *
 * [revision] is a local exact-target revision, not a backend transaction id.
 * Source-observable identity/settings/editability changes invalidate it; catalog-only changes do not.
 *
 * @throws IllegalArgumentException if [revision] is negative, [sessionName] is blank,
 * [KodexAgentSettings.autoCompactionTokenLimit] is non-positive.
 */
public data class SessionSettingsSnapshot(
    public val revision: Long,
    public val sessionName: String,
    public val settings: KodexAgentSettings,
    public val editable: Boolean,
    /** Session title is never an Agent-level configuration field. */
    public val canRenameSession: Boolean = true,
    /** Explicit unavailability projection when the bound provider or ACP client was deleted/disabled. */
    public val unavailableReason: ExecutionUnavailableReason? = null,
    /** Live config options observed from an active ACP bridge, if any; overrides cached client options. */
    public val liveAcpConfigOptions: List<AcpConfigOption> = emptyList(),
    /** True while an execution-configuration command is still present in the turn-control queue. */
    public val executionConfigurationQueued: Boolean = false,
) {
    init {
        require(revision >= 0) { "A Session Settings revision must not be negative." }
        require(sessionName.isNotBlank()) { "A Session Settings name must not be blank." }
        val limit = settings.autoCompactionTokenLimit
        require(limit == null || limit > 0L) {
            "A Session Settings autoCompactionTokenLimit must be null or positive."
        }
    }
}

/** Exact target availability. Unavailable is not an editable empty/default Session. */
public sealed interface SessionSettingsDataState {
    public data object Unavailable : SessionSettingsDataState
    public data class Available(public val snapshot: SessionSettingsSnapshot) : SessionSettingsDataState
}

/**
 * Infrastructure port bound to one exact persisted Session binding or no target, transferred to the component.
 * Never resolves the active tab again during delayed commands or CAS retries.
 */
public interface SessionSettingsDataSource : AutoCloseable {
    /** Current availability; observation itself does not initiate an edit. */
    public val state: StateFlow<SessionSettingsDataState>

    /**
     * Updates non-execution session fields (`autoCompactionTokenLimit`, `requestUserInputMode`) at [expectedRevision].
     * Never used to switch `(environmentId, cwd, runner)`; use [tryReconfigureExecution] for execution changes.
     *
     * @throws CancellationException if the caller/source/binding expires while waiting or retrying.
     * @throws Exception if the underlying read/CAS/update fails.
     */
    public suspend fun tryUpdateSettings(
        expectedRevision: Long,
        settings: KodexAgentSettings,
    ): Boolean

    /**
     * Atomically reconfigures `(environmentId, cwd, runner)` at [expectedRevision], backed by
     * `reconfigureAgentExecution`. Handles provider/model/reasoning/service-tier changes, ACP client
     * switching, ACP config overrides, `Responses <-> Acp` switching, and workspace changes.
     *
     * @throws CancellationException if the caller/source/binding expires while waiting or retrying.
     * @throws Exception if the underlying transport/backend operation fails unexpectedly.
     */
    public suspend fun tryReconfigureExecution(
        expectedRevision: Long,
        request: ReconfigureAgentExecutionRequest,
    ): ReconfigureAgentExecutionResult

    /** Apply only [optionId] on this bound client. Hosts with a patch port should override this directly. */
    public suspend fun tryUpdateAcpConfigOption(
        expectedRevision: Long,
        optionId: String,
        value: String,
    ): ReconfigureAgentExecutionResult {
        val snapshot = (state.value as? SessionSettingsDataState.Available)?.snapshot
            ?.takeIf { it.revision == expectedRevision && it.editable }
        val current = snapshot?.settings?.runner?.providerConfig as? AgentProviderConfig.Acp
        if (snapshot == null || current == null) {
            return ReconfigureAgentExecutionResult.Rejected(ReconfigureAgentExecutionRejection.BaselineMismatch)
        }
        return tryReconfigureExecution(
            expectedRevision,
            ReconfigureAgentExecutionRequest(
                targetCwd = snapshot.settings.cwd,
                targetProviderConfig = current.copy(configOverrides = current.configOverrides + (optionId to value)),
            ),
        )
    }

    /**
     * Attempts the already trimmed, nonblank name at the frozen revision.
     * Rename admission is revision-based, not gated by configuration [SessionSettingsSnapshot.editable].
     *
     * @throws IllegalArgumentException if a binding-backed source receives a blank [sessionName].
     * @throws CancellationException if the caller/source/binding expires.
     * @throws Exception if the underlying operation fails.
     */
    public suspend fun tryRenameSession(expectedRevision: Long, sessionName: String): Boolean

    /** Idempotently releases only this binding/observation, never the Session or catalogs. */
    override fun close(): Unit
}

/**
 * Polymorphic render state for `Settings > Current session`.
 *
 * Unavailable renders "No selected session" with no identity/configuration controls.
 * Available renders Identity, working directory, one Provider selector, provider-specific controls,
 * and shared Session behavior
 * (Questions, Auto-compaction token limit).
 */
public sealed interface SessionSettingsState {
    public data object Unavailable : SessionSettingsState

    /**
     * For `Responses`, [modelOptions] reflects the bound provider's catalog plus the current model,
     * deduplicated; for `Acp`, [acpConfigOptions] reflects live or cached ACP client options.
     *
     * @throws IllegalArgumentException if [modelOptions] repeats or omits the current `Responses` model.
     */
    public data class Available(
        public val snapshot: SessionSettingsSnapshot,
        public val providerOptions: List<ProviderSummary> = emptyList(),
        public val modelOptions: List<OpenAiModelId> = emptyList(),
        public val acpClientOptions: List<AcpClientConfig> = emptyList(),
        public val acpConfigOptions: List<AcpConfigOption> = emptyList(),
        public val environmentOptions: List<EnvironmentDescriptor> = emptyList(),
        public val reconfigureError: String? = null,
        /** Local workspace draft. Its presence means Provider is Unselected, not the bound provider. */
        public val pendingCwd: AgentCwd? = null,
        public val pendingConfigurationLabel: String? = configurationPendingLabel(snapshot.executionConfigurationQueued, false),
        public val acpClientName: String? = null,
    ) : SessionSettingsState {
        public val effectiveCwd: AgentCwd get() = pendingCwd ?: snapshot.settings.cwd

        init {
            require(modelOptions.distinct().size == modelOptions.size) {
                "Session Settings model options must be unique."
            }
            val runner = snapshot.settings.runner.providerConfig
            if (runner is AgentProviderConfig.Responses) {
                require(runner.model in modelOptions) {
                    "The current Session model must be selectable."
                }
            }
        }
    }
}

/**
 * Reference-identity selection handle owned by the parent, bound at open time.
 * Render [selection] directly; do not mirror its browser/draft.
 *
 * @throws IllegalArgumentException if [expectedRevision] is negative.
 */
public class SessionWorkingDirectoryPicker(
    public val expectedRevision: Long,
    public val selection: WorkingDirectoryViewModel,
) {
    init { require(expectedRevision >= 0) { "A working-directory picker revision must not be negative." } }
}

/**
 * Reference-identity rename handle. The exact child owns draft/validation, the parent owns target
 * and dismissal. Render with SessionRenamePopup's Labeled presentation; disposal closes this child.
 *
 * @throws IllegalArgumentException if [expectedRevision] is negative.
 */
public class SessionSettingsRename(
    public val expectedRevision: Long,
    public val viewModel: SessionRenameViewModel,
) {
    init { require(expectedRevision >= 0) { "A rename request revision must not be negative." } }
}

/**
 * Narrow dependencies, not a full RPC/global store. The ViewModel takes ownership of [source] only.
 * [providerCatalogs], [acpClients], [environments], and [defaultNewSessionSettings] are borrowed.
 */
public data class SessionSettingsDependencies(
    public val source: SessionSettingsDataSource,
    public val providerCatalogs: StateFlow<List<ProviderCatalogEntry>>,
    public val acpClients: StateFlow<List<AcpClientConfig>>? = null,
    public val environments: StateFlow<List<EnvironmentDescriptor>>? = null,
    public val defaultNewSessionSettings: StateFlow<KodexNewSessionSettings>? = null,
    public val createDirectoryPicker: (environmentId: String, currentDirectory: String) -> DirectoryPickerViewModel? = { _, _ -> null },
    public val reportUnhandledError: ((Throwable, String) -> Unit)? = null,
)

/**
 * Polymorphic `Settings > Current session` owner, bound to one exact target (`Responses` | `Acp`).
 * Commands are dispatcher-confined and non-suspending admission; closed/stale/unavailable commands
 * do nothing. Frozen commands enter one FIFO local queue.
 */
public interface SessionSettingsViewModel : AutoCloseable {
    public val state: StateFlow<SessionSettingsState>
    public val directoryPicker: StateFlow<SessionWorkingDirectoryPicker?>
    public val rename: StateFlow<SessionSettingsRename?>

    /** Selects a Responses provider for the effective workspace, including from ACP or Unselected. */
    public fun updateProvider(expectedRevision: Long, providerId: String?): Unit

    /** Updates `Responses.model` via `reconfigureAgentExecution`. */
    public fun updateModel(expectedRevision: Long, model: OpenAiModelId): Unit

    /** Updates `Responses.reasoning.effort` via `reconfigureAgentExecution`. */
    public fun updateReasoningEffort(expectedRevision: Long, reasoningEffort: ReasoningEffort): Unit

    /** Updates `Responses.serviceTier` via `reconfigureAgentExecution`. */
    public fun updateServiceTier(expectedRevision: Long, serviceTier: ServiceTier): Unit

    /** Updates `autoCompactionTokenLimit` (`null` restores automatic default). */
    public fun updateAutoCompactionTokenLimit(expectedRevision: Long, limit: Long?): Unit

    /** Updates `requestUserInputMode`. */
    public fun updateRequestUserInputMode(expectedRevision: Long, mode: RequestUserInputMode): Unit

    /** Selects an online ACP client [clientConfigId] for the effective workspace. */
    public fun selectAcpClient(expectedRevision: Long, clientConfigId: String): Unit

    /** Updates one dynamic ACP config override [optionId] -> [value] through the bound source. */
    public fun updateAcpConfigOption(expectedRevision: Long, optionId: String, value: String): Unit

    /** Explicit atomic execution reconfiguration for the target working location and provider. */
    public fun reconfigureExecution(
        expectedRevision: Long,
        targetCwd: AgentCwd,
        targetProviderConfig: AgentProviderConfig,
    ): Unit

    /** Opens the workspace directory picker for the current editable revision. */
    public fun requestWorkingDirectory(expectedRevision: Long): Unit

    /** Consumes/closes only the current exact handle without writing. */
    public fun dismissWorkingDirectoryPicker(expected: SessionWorkingDirectoryPicker): Boolean

    /** Opens an exact rename child for current revision even when configuration is noneditable. */
    public fun requestRename(expectedRevision: Long): Unit

    /** Closes only the exact current rename child; stale completion cannot dismiss a replacement. */
    public fun dismissRename(expected: SessionSettingsRename): Boolean

    /** Dismisses a visible reconfiguration rejection message. */
    public fun dismissReconfigureError(): Unit

    /** Discards unaccepted interactions and workspace staging, keeping observations alive. */
    public fun hidePage(): Unit

    /** Idempotently rejects edits, disposes all children, closes source, and cancels pending commands. */
    override fun close(): Unit
}
