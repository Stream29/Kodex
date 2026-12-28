package io.github.stream29.kodex.app.settings.contract

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerBrowser
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationProviderOption
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuEntry
import io.github.stream29.kodex.app.workingdirectory.contract.WorkspaceDirectoryViewModel
import io.github.stream29.kodex.cli.settings.SettingsNavState
import io.github.stream29.kodex.cli.settings.SettingsScope
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.rpc.models.SettingChoice
import io.github.stream29.kodex.rpc.models.SharedSettingsPatch
import io.github.stream29.kodex.rpc.models.SharedSettingsSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

/** Complete contents of one CAS domain, never a copy of the effective settings. */
public data class SharedPreferencesLayer(
    public val scope: SettingsScope,
    public val revision: Long,
    public val patch: SharedSettingsPatch,
    public val directories: List<AgentCwd>,
    public val rejected: List<AgentCwd> = emptyList(),
)

public interface SharedPreferencesDependencies {
    public val providerCatalogs: StateFlow<List<ProviderCatalogEntry>>
    public val environments: StateFlow<List<EnvironmentDescriptor>>
    public val acpClients: StateFlow<List<AcpClientConfig>>
    public val snapshots: StateFlow<SharedSettingsSnapshot>
    public suspend fun read(): SharedSettingsSnapshot
    /** Null is a revision conflict; a transport error does not authorize replay. */
    public suspend fun compareAndSet(layer: SharedPreferencesLayer): SharedSettingsSnapshot?

    /**
     * Optional directory browser bound to one target environment and initial launch base.
     * Implementations must not attach session recent-directory recording.
     */
    public fun createDirectoryBrowser(
        environmentId: String,
        initialDirectory: String,
    ): DirectoryPickerBrowser? = null
}

/** Display projection of one stored [AgentCwd] entry without exposing its raw environment ID. */
public data class SharedDirectoryItem(
    public val value: AgentCwd,
    public val displayLabel: String,
    public val rejected: Boolean = false,
    public val statusLabel: String? = null,
    public val unavailable: Boolean = false,
)

/** Effective default workspace and default ACP runner conflict across visible layers. */
public data class SharedWorkspaceRunnerConflict(
    public val workspaceLabel: String,
    public val workspaceSource: String,
    public val runnerLabel: String,
    public val runnerEnvironmentLabel: String,
    public val runnerSource: String,
)

/** Pure value snapshot for `defaultWorkspace`, paired with the shared workspace picker dialog. */
public data class SharedPreferenceWorkspaceField(
    public val key: String,
    public val label: String,
    public val triggerLabel: String,
    public val source: String? = null,
    public val statusLabel: String? = null,
    public val warning: Boolean = false,
    public val defaultLabel: String,
    public val defaultSource: String? = null,
    public val isDefaultSelected: Boolean,
    public val isUnsetSelected: Boolean,
    public val selectedWorkspaceLabel: String? = null,
) {
    public val isOverridden: Boolean get() = !isDefaultSelected
    public val canReset: Boolean get() = isOverridden
}

public enum class SharedDirectoryTarget { ContextDirectory, DefaultWorkspace }

/** Referential handle for one open workspace picker modal owned by [SharedPreferencesViewModel]. */
public class SharedDirectoryPicker(
    public val scope: SettingsScope,
    public val target: SharedDirectoryTarget,
    public val viewModel: WorkspaceDirectoryViewModel,
)

public data class SharedPreferenceOption(
    public val key: String,
    public val label: String,
    internal val patch: SharedSettingsPatch?,
    public val source: String? = null,
) {
    public val enabled: Boolean get() = patch != null
    public val displayLabel: String get() = if (source == null || key == "default") label else "$label ($source)"
}

public data class SharedPreferenceField(
    public val key: String,
    public val label: String,
    public val selectedKey: String,
    public val options: List<SharedPreferenceOption>,
) {
    public val isOverridden: Boolean get() = selectedKey != "default"
    public val canReset: Boolean get() = isOverridden && options.any { it.key == "default" && it.enabled }
}

/**
 * Pure value snapshot for one complete [LlmConfig] cascade setting (`defaultRunner` or `sessionTitle`).
 * Structural equality covers the layer value, inherited summary, visible provider/model capabilities,
 * ACP clients, and resource origins so stale menu confirmations are rejected reliably.
 */
public data class SharedPreferenceCascadeField(
    public val key: String,
    public val label: String,
    public val triggerLabel: String,
    public val source: String? = null,
    public val warning: Boolean = false,
    public val isLegacy: Boolean = false,
    internal val defaultLabel: String,
    internal val defaultSource: String? = null,
    internal val isDefaultSelected: Boolean,
    internal val isUnsetSelected: Boolean,
    internal val selectedConfig: LlmConfig?,
    internal val providerOptions: List<RuntimeConfigurationProviderOption>,
    internal val acpClients: List<AcpClientConfig> = emptyList(),
    internal val providerOrigins: Map<String, String> = emptyMap(),
    internal val clientOrigins: Map<String, String> = emptyMap(),
    internal val supportsAcp: Boolean = false,
) {
    public val isOverridden: Boolean get() = !isDefaultSelected
    public val canReset: Boolean get() = isOverridden
}

/** Projects [SharedPreferenceCascadeField] using the shared lazy runtime menu builder without apply-and-resume leaves. */
public expect fun SharedPreferenceCascadeField.toMenuEntries(
    onSelectDefault: () -> Unit,
    onSelectUnset: () -> Unit,
    onSelectConfig: (LlmConfig) -> Unit,
): List<RuntimeMenuEntry>

/** Ordered section item preserving flat choices and complete-config cascade menus together. */
public sealed interface SharedPreferenceEntry {
    public val key: String

    public data class Choice(public val field: SharedPreferenceField) : SharedPreferenceEntry {
        override val key: String get() = this.field.key
    }

    public data class Cascade(public val field: SharedPreferenceCascadeField) : SharedPreferenceEntry {
        override val key: String get() = this.field.key
    }

    public data class Workspace(public val field: SharedPreferenceWorkspaceField) : SharedPreferenceEntry {
        override val key: String get() = this.field.key
    }
}

public data class SharedPreferencesPage(
    public val layer: SharedPreferencesLayer,
    public val sections: Map<String, List<SharedPreferenceEntry>>,
    public val inheritedDirectories: List<AgentCwd>,
    public val directoryItems: List<SharedDirectoryItem> = emptyList(),
    public val inheritedDirectoryItems: List<SharedDirectoryItem> = emptyList(),
    public val workspaceRunnerConflict: SharedWorkspaceRunnerConflict? = null,
)

public data class SharedPreferencesState(
    public val pages: Map<SettingsScope, SharedPreferencesPage> = emptyMap(),
    public val activeDirectoryPicker: SharedDirectoryPicker? = null,
    public val saving: Boolean = false,
    public val error: String? = null,
    public val closed: Boolean = false,
)

/** Commands refer to the rendered layer so an old menu cannot overwrite a newer snapshot. */
public interface SharedPreferencesViewModel : AutoCloseable {
    public val state: StateFlow<SharedPreferencesState>
    public fun refresh(): Unit
    /** Selects a flat choice field; ignores `defaultWorkspace`, `defaultRunner`, and `sessionTitle`. */
    public fun select(page: SharedPreferencesPage, fieldKey: String, optionKey: String): Unit
    /** Replaces `defaultWorkspace` atomically on [page] after revalidating against live state and visible resources. */
    public fun selectDefaultWorkspace(page: SharedPreferencesPage, choice: SettingChoice<AgentCwd>): Unit
    /** Replaces `defaultRunner` atomically on [page] after revalidating against live state and visible resources. */
    public fun selectDefaultRunner(page: SharedPreferencesPage, choice: SettingChoice<LlmConfig>): Unit
    /** Replaces `sessionTitle` atomically on [page] after revalidating against live state and visible resources. */
    public fun selectSessionTitle(page: SharedPreferencesPage, choice: SettingChoice<LlmConfig.Structured>): Unit
    public fun resetOverrides(page: SharedPreferencesPage): Unit
    /** Opens the shared workspace picker modal for [target], bound to [page] and [caller]. */
    public fun openDirectoryPicker(
        page: SharedPreferencesPage,
        target: SharedDirectoryTarget,
        caller: UserContext,
    ): Unit
    /** Dismisses and closes [expected] only while it is still the active picker instance. */
    public fun dismissDirectoryPicker(expected: SharedDirectoryPicker): Boolean
    /** Dismisses any active directory picker, returning true if one was open. */
    public fun dismissActiveDirectoryPicker(): Boolean
    /** Updates the active page and caller context, closing any picker whose page, scope, or caller changed. */
    public fun setContext(navigation: SettingsNavState, caller: UserContext): Unit = Unit
    public fun removeDirectory(page: SharedPreferencesPage, directory: AgentCwd): Unit
    public fun acceptDirectory(page: SharedPreferencesPage, directory: AgentCwd, accepted: Boolean): Unit
    override fun close(): Unit
}

/** Per-command feedback handle captured before admitting a shared preferences write or refresh. */
public interface SharedPreferencesOperationFeedback {
    /** Called synchronously after admission CAS succeeds and before launching the command. */
    public fun accepted(): Unit

    /**
     * Reports failure of an accepted write. A null [error] denotes an expected revision conflict,
     * never an unhandled exception.
     */
    public fun failed(operation: String, error: Throwable?): Unit
}

/**
 * Optional host capability implemented alongside [SharedPreferencesDependencies] to route
 * accepted shared-preference write failures between this window's banner and application fallback.
 */
public interface SharedPreferencesHostFeedback {
    /** The layer currently displaying a shared-preference write failure banner for this window, or null. */
    public val activeFailureBannerScope: StateFlow<SettingsScope?>

    /**
     * Captures the current banner slot and visibility without side effects.
     * A null [scope] denotes manual refresh; a non-null [scope] denotes a layer write.
     */
    public fun capture(
        source: SharedPreferencesViewModel,
        scope: SettingsScope?,
    ): SharedPreferencesOperationFeedback
}

/** Read-only stream of the layer currently showing this window's shared-preference write failure banner, if hosted. */
public expect val SharedPreferencesViewModel.activeFailureBannerScope: StateFlow<SettingsScope?>?

public expect fun createSharedPreferencesViewModel(
    dependencies: SharedPreferencesDependencies,
    ownerScope: CoroutineScope,
): SharedPreferencesViewModel
