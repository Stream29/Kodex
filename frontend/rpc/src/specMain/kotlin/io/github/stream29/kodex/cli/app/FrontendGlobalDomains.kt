package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogInvalidation
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogInvalidationSource
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupReads
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SidebarSettingsViewModel
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerViewModel
import io.github.stream29.kodex.app.pathpicker.contract.RecentDirectoriesRegistry
import io.github.stream29.kodex.app.settings.contract.AccessSettingsViewModel
import io.github.stream29.kodex.app.settings.contract.GlobalSettingsViewModel
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginViewModelFactory
import io.github.stream29.kodex.cli.auth.KodexAuthLoginAttempt
import io.github.stream29.kodex.cli.rpc.RpcGlobalSettings
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.AccessPasswordChangeResult
import io.github.stream29.kodex.rpc.models.AccountEmailStatus
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.UserContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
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
    public val sessionGroups: SessionGroupReads,
    public val catalogChanges: SharedFlow<Long>,
    public val recentDirectories: RecentDirectoriesRegistry,
    public val catalogInvalidations: CatalogInvalidationSource? = null,
    public val tabInvalidations: Flow<Pair<CatalogInvalidation, Long?>>? = null,
)

/** An outer null status in [onAccountEmailStatus] only notifies that the prior observation is invalidated. */
public expect suspend fun FrontendApplicationContext.openFrontendGlobalDomains(
    global: GlobalBusiness,
    onAccountEmailStatus: (UserContext, AccountEmailStatus?) -> Unit = { _, _ -> },
    runPasswordChange: (suspend (suspend () -> AccessPasswordChangeResult) -> AccessPasswordChangeResult)? = null,
    startLogin: suspend (OAuthTarget, CoroutineScope, ResourceScope) -> KodexAuthLoginAttempt,
): FrontendGlobalDomains
