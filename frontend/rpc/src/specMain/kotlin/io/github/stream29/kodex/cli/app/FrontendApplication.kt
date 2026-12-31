package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.rpc.models.AgentTurnError
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupReads
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentSummaryStore
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SidebarLocalSeed
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SidebarSettingsViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentFilesPort
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.FrontendToastHost
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerViewModel
import io.github.stream29.kodex.app.pathpicker.contract.RecentDirectoriesRegistry
import io.github.stream29.kodex.app.schedules.SchedulesCatalogPort
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.NewSessionViewModelFactory
import io.github.stream29.kodex.frontend.component.session.contract.AgentTabRegistry
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginViewModelFactory
import io.github.stream29.kodex.app.settings.contract.SettingsViewModelFactory
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.frontend.rpc.cache.FrontendWorkspaceCache
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.AccessPasswordChangeResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow

/**
 * Installs a typed frontend service graph, without inspecting a physical connection or a legacy
 * service proxy. Hosts own the HTTP client; domain bindings own exact objects and subscriptions.
 * [environmentFiles], if provided, binds file operations to the same authenticated,
 * failure-observed global service as the other domains.
 */
public expect fun httpFrontendServices(
    client: BusinessHttpClient,
    environmentFiles: ((GlobalBusiness, (BusinessCallException) -> Unit) -> EnvironmentFilesPort)? = null,
): FrontendApplicationServices

/**
 * Check the host's preloaded partition before consuming seeds or starting business subscriptions.
 * @param refreshProfileRole Enable one session query per Profile entry for hosts that keep the
 * workspace open across role changes. Disabled by default.
 * @param cache Optional host-injected client SQLite cache configuration bound strictly to this
 * authenticated session's verified subject, canonical backend address, and role lifecycle.
 */
public expect fun httpFrontendServices(
    client: BusinessHttpClient,
    onlineWakeups: Flow<Unit>,
    environmentFiles: ((GlobalBusiness, (BusinessCallException) -> Unit) -> EnvironmentFilesPort)? = null,
    validateSession: (io.github.stream29.kodex.rpc.models.AuthSession) -> Unit = {},
    runPasswordChange: (suspend (UserContext, suspend () -> AccessPasswordChangeResult) -> AccessPasswordChangeResult)? = null,
    refreshProfileRole: Boolean = false,
    cache: FrontendWorkspaceCache? = null,
): FrontendApplicationServices

/** Returns whether a frontend startup read failed temporarily, rather than being rejected. */
public expect fun Throwable.isRetryableFrontendReadFailure(): Boolean

public expect suspend fun <R> withFrontendApplication(
    services: FrontendApplicationServices,
    workingDirectory: String = "",
    applicationWidth: Int? = null,
    backendUrl: String? = null,
    initialSidebarSeed: SidebarLocalSeed? = null,
    initialWorkspaceSeed: WorkspaceLocalSeed? = null,
    onUpgradeRequired: ((Throwable) -> Boolean)? = null,
    render: suspend CoroutineScope.(KodexApplication) -> R,
): R

public fun interface FrontendApplicationServices {
    public suspend fun open(context: FrontendApplicationContext): FrontendApplicationBinding
}

public class FrontendApplicationContext internal constructor(
    public val scope: CoroutineScope,
    public val workingDirectory: String,
    public val applicationWidth: Int?,
    public val backendUrl: String?,
    public val initialSidebarSeed: SidebarLocalSeed? = null,
    public val initialWorkspaceSeed: WorkspaceLocalSeed? = null,
    public val reportUnhandledError: (Throwable) -> Unit,
    public val authenticationExpired: StateFlow<String?>,
    public val onAuthExpired: (Throwable) -> Unit,
    public val onSubscriptionFailure: (String, Throwable) -> Unit,
    public val onSubscriptionRecovered: () -> Unit,
    private val registerCleanup: (suspend () -> Unit) -> Unit,
    internal val application: StateFlow<ApplicationViewModel?> = MutableStateFlow(null),
) {
    internal var onlineWakeups: Flow<Unit> = emptyFlow()
    internal var upgradeQuiesced: StateFlow<Boolean> = MutableStateFlow(false)
    internal var toastHost: FrontendToastHost? = null
    /** Register each acquired domain binding during assembly, including before a later open fails. */
    public fun onClose(action: suspend () -> Unit): Unit = registerCleanup(action)
}

/** Domain registrations are assembled by the host; the application lends them only to their consumers. */
public class FrontendApplicationBinding(
    public val sessions: AgentTabRegistry,
    public val summaries: AgentSummaryStore,
    public val sessionGroups: SessionGroupReads,
    public val newSession: NewSessionViewModelFactory,
    public val settings: (root: () -> ApplicationViewModel) -> SettingsViewModelFactory,
    public val login: OpenAiLoginViewModelFactory,
    public val directoryPicker: (path: String, environmentId: String) -> DirectoryPickerViewModel,
    public val newLineKey: StateFlow<NewLineKey>,
    public val sidebarSettings: SidebarSettingsViewModel,
    public val recentEnvironment: String,
    public val reportFrontendError: suspend (String?) -> Unit,
    public val schedules: SchedulesCatalogPort? = null,
    public val subagents: io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SubagentReads? = null,
    public val turnErrors: Flow<AgentTurnError> = emptyFlow(),
    public val environmentFilesPort: EnvironmentFilesPort? = null,
    public val recentDirectories: RecentDirectoriesRegistry? = null,
)
