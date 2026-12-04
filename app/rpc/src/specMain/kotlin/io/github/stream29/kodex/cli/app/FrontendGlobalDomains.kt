package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.app.application.contract.ApplicationSessionCatalog
import io.github.stream29.kodex.app.application.contract.SidebarSettingsViewModel
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModel
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogEntry
import io.github.stream29.kodex.app.settings.contract.AccessSettingsViewModel
import io.github.stream29.kodex.app.settings.contract.GlobalSettingsViewModel
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginViewModelFactory
import io.github.stream29.kodex.cli.auth.KodexAuthLoginAttempt
import io.github.stream29.kodex.cli.rpc.RpcGlobalSettings
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.rpc.contract.GlobalRpc
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.OAuthTarget
import kotlinx.coroutines.CoroutineScope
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
        suspend (SessionCatalogEntry) -> PersistedSessionViewModel,
        suspend (SessionCatalogEntry, String) -> Unit,
    ) -> ApplicationSessionCatalog,
) {
    public fun sessionGroups(
        open: suspend (SessionCatalogEntry) -> PersistedSessionViewModel,
        rename: suspend (SessionCatalogEntry, String) -> Unit,
    ): ApplicationSessionCatalog = catalog(open, rename)
}

public expect suspend fun FrontendApplicationContext.openFrontendGlobalDomains(
    global: GlobalBusiness,
    startLogin: suspend (OAuthTarget, CoroutineScope) -> KodexAuthLoginAttempt,
): FrontendGlobalDomains

/**
 * Temporary in-process port for unchanged draft/settings and CLI consumers. Never opens kRPC,
 * is not registered as a service, and has no legacy OAuth identity. Remove once these consumers
 * accept GlobalBusiness directly in the coordinated cutover.
 */
public expect fun globalBusinessViewPort(business: GlobalBusiness): GlobalRpc
