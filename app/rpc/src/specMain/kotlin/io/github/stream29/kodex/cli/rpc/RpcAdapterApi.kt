@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.rpc



import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.app.applicationpreferences.ApplicationPreferencesViewModel
import io.github.stream29.kodex.app.contextsourcesettings.ContextSourceSettingsViewModel
import io.github.stream29.kodex.app.environmentsettings.EnvironmentSettingsViewModel
import io.github.stream29.kodex.app.hooksettings.HookSettingsViewModel
import io.github.stream29.kodex.app.mcpsettings.McpSettingsViewModel
import io.github.stream29.kodex.app.providerssettings.ProvidersSettingsViewModel
import io.github.stream29.kodex.app.sessiontitlesettings.SessionTitleSettingsViewModel
import io.github.stream29.kodex.app.settings.contract.GlobalSettingsEffect
import io.github.stream29.kodex.app.settings.contract.GlobalSettingsViewModel
import io.github.stream29.kodex.app.settings.contract.NewSessionSettingsViewModel
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.SessionSettingsDataSource
import io.github.stream29.kodex.app.settings.contract.SessionSettingsDataState
import io.github.stream29.kodex.cli.auth.KodexAuthLoginAttempt
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.rpc.contract.SuspendMutableStateFlow
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.OAuthTarget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** Independent backend observations, not a locally writable combined settings snapshot. */
public expect class RpcGlobalSettings : AutoCloseable {
    public val settings: SuspendMutableStateFlow<BackendSettings>
    public val providers: StateFlow<List<ProviderSummary>>
    public val providerCatalogs: StateFlow<List<ProviderCatalogEntry>>
    public val models: StateFlow<List<ModelInfo>>
    public val mcp: StateFlow<List<McpManagedServerState>>
    public val environments: StateFlow<List<EnvironmentDescriptor>>
    public val sidebarWidths: StateFlow<Pair<Int, Int>>
    public fun ensureActive(): Unit

    /** Width changes are intentionally never persisted in either settings file. */
    public fun resizeSidebars(left: Int, right: Int)

    override fun close(): Unit

    public companion object {
        public suspend fun open(
            rpc: GlobalBusiness,
            scope: CoroutineScope,
            applicationWidth: Int,
        ): RpcGlobalSettings
    }
}

/** Stable child composition and host ports; accepted writes use the original application queue. */
public expect class RpcGlobalEditor(
    global: RpcGlobalSettings,
    rpc: GlobalBusiness,
    applicationScope: CoroutineScope,
    startLogin: (suspend (OAuthTarget, CoroutineScope) -> KodexAuthLoginAttempt)? = null,
    clearLocalBrowserData: (suspend () -> Unit)? = null,
) : GlobalSettingsViewModel {
    override val environmentSettings: EnvironmentSettingsViewModel
    override val contextSourceSettings: ContextSourceSettingsViewModel
    override val sessionTitleSettings: SessionTitleSettingsViewModel
    override val applicationPreferences: ApplicationPreferencesViewModel
    override val providersSettings: ProvidersSettingsViewModel
    override val mcpSettings: McpSettingsViewModel
    override val hookSettings: HookSettingsViewModel
    override val frontendErrorHooks: HookSettingsViewModel
    override val effects: Flow<GlobalSettingsEffect>
    override val operationFailure: StateFlow<io.github.stream29.kodex.app.settings.contract.SettingsOperationFailure?>
    override fun dismissOperationFailure(): Unit
    override fun close(): Unit
}

/**
 * Host composition of a real defaults component and its independent application-scope write queue.
 * All projection, revisions and command admission belong to the component; this adapter owns only
 * field-specific backend writes and queue disposal. Closing the child cannot cancel accepted writes.
 */
public expect fun RpcNewSessionSettings(
    global: RpcGlobalSettings,
    applicationScope: CoroutineScope,
): NewSessionSettingsViewModel

/** Local availability, not a remote execution state or a synthetic Agent lifecycle. */
public sealed interface SessionViewStatus {
    public data object Loading : SessionViewStatus
    public data object Ready : SessionViewStatus
    public data object Missing : SessionViewStatus
    public data class Failed(public val cause: Throwable) : SessionViewStatus
    public data object Closed : SessionViewStatus
}

/**
 * No persisted target was captured. Never resolves a selected tab or supplies editable defaults.
 * Stateless across popup owners: disposal is a no-op and cannot affect another popup.
 */
public expect object UnavailableSessionSettingsDataSource : SessionSettingsDataSource {
    override val state: StateFlow<SessionSettingsDataState>
    override suspend fun tryUpdateSettings(
        expectedRevision: Long,
        settings: KodexAgentSettings,
    ): Boolean
    override suspend fun tryRenameSession(expectedRevision: Long, sessionName: String): Boolean
    override fun close(): Unit
}
