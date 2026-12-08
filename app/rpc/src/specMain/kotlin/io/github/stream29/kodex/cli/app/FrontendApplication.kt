package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.app.application.contract.ApplicationSessionCatalog
import io.github.stream29.kodex.app.application.contract.ApplicationViewModel
import io.github.stream29.kodex.app.application.contract.SidebarSettingsViewModel
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerViewModel
import io.github.stream29.kodex.app.schedules.SchedulesCatalogPort
import io.github.stream29.kodex.app.session.contract.NewSessionViewModelFactory
import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModelRegistry
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginViewModelFactory
import io.github.stream29.kodex.app.settings.contract.SettingsViewModelFactory
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.contract.http.AcpBusiness
import io.github.stream29.kodex.rpc.local.FrontendRpcConnection
import io.github.stream29.kodex.rpc.models.FrontendErrorAdmission
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

/** Legacy development entry, removed in the coordinated cutover. */
public expect suspend fun <R> withFrontendApplication(
    connection: FrontendRpcConnection,
    workingDirectory: String = "",
    applicationWidth: Int? = null,
    backendUrl: String? = null,
    render: suspend CoroutineScope.(KodexApplication) -> R,
): R

/**
 * Installs a typed frontend service graph, without inspecting a physical connection or a legacy
 * service proxy. Hosts own the HTTP client; domain bindings own exact objects and subscriptions.
 */
public expect fun httpFrontendServices(client: BusinessHttpClient): FrontendApplicationServices

public expect suspend fun <R> withFrontendApplication(
    services: FrontendApplicationServices,
    workingDirectory: String = "",
    applicationWidth: Int? = null,
    backendUrl: String? = null,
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
    public val reportUnhandledError: (Throwable) -> Unit,
    public val authenticationExpired: StateFlow<String?>,
    public val onAuthExpired: (Throwable) -> Unit,
    public val onSubscriptionFailure: (String, Throwable) -> Unit,
    public val onSubscriptionRecovered: () -> Unit,
    private val registerCleanup: (suspend () -> Unit) -> Unit,
) {
    /** Register each acquired domain binding during assembly, including before a later open fails. */
    public fun onClose(action: suspend () -> Unit): Unit = registerCleanup(action)
}

/** Domain registrations are assembled by the host; the application lends them only to their consumers. */
public class FrontendApplicationBinding(
    public val sessions: PersistedSessionViewModelRegistry,
    public val sessionGroups: ApplicationSessionCatalog,
    public val newSession: NewSessionViewModelFactory,
    public val settings: (root: () -> ApplicationViewModel) -> SettingsViewModelFactory,
    public val login: OpenAiLoginViewModelFactory,
    public val directoryPicker: (path: String, environmentId: String) -> DirectoryPickerViewModel,
    public val newLineKey: StateFlow<NewLineKey>,
    public val sidebarSettings: SidebarSettingsViewModel,
    public val recentEnvironment: String,
    public val reportFrontendError: suspend (String?) -> FrontendErrorAdmission,
    /** Optional on legacy and injected hosts; HTTP hosts use the same client as other domains. */
    public val acp: AcpBusiness? = null,
    public val schedules: SchedulesCatalogPort? = null,
)
