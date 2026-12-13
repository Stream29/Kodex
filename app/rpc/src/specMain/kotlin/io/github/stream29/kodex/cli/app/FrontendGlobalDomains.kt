package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.app.application.contract.ApplicationSessionCatalog
import io.github.stream29.kodex.app.application.contract.SidebarSettingsViewModel
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModel
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.app.settings.contract.AccessSettingsViewModel
import io.github.stream29.kodex.app.settings.contract.GlobalSettingsViewModel
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginViewModelFactory
import io.github.stream29.kodex.cli.auth.KodexAuthLoginAttempt
import io.github.stream29.kodex.cli.rpc.RpcGlobalSettings
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.OAuthTarget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** Global parts of FrontendApplicationBinding; Agent view lifetimes remain with their own adapter. */
public class FrontendGlobalDomains internal constructor(
    public val global: GlobalBusiness,
    public val settings: RpcGlobalSettings,
    public val directoryPicker: (path: String, environmentId: String) -> DirectoryPickerViewModel,
    public val editSettings: () -> GlobalSettingsViewModel,
    public val editAccess: () -> AccessSettingsViewModel,
    public val login: OpenAiLoginViewModelFactory,
    public val newLineKey: StateFlow<NewLineKey>,
    public val sidebarSettings: SidebarSettingsViewModel,
    public val recentEnvironment: String,
    private val catalog: (
        suspend (AgentId, String?, String, AgentCompletionOutcome?, SessionLifecycle, Boolean) -> PersistedSessionViewModel,
        suspend (AgentId, String) -> Unit,
    ) -> ApplicationSessionCatalog,
    public val catalogChanges: Flow<Long>,
) {
    /** Opens a local tab using the row's last observed display metadata as initial values. */
    public fun sessionGroups(
        open: suspend (AgentId, String?, String, AgentCompletionOutcome?, SessionLifecycle, Boolean) -> PersistedSessionViewModel,
        rename: suspend (AgentId, String) -> Unit,
    ): ApplicationSessionCatalog = catalog(open, rename)
}

public expect suspend fun FrontendApplicationContext.openFrontendGlobalDomains(
    global: GlobalBusiness,
    startLogin: suspend (OAuthTarget, CoroutineScope) -> KodexAuthLoginAttempt,
): FrontendGlobalDomains
