package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.app.settings.contract.SettingsIdentity
import io.github.stream29.kodex.app.settings.contract.SharedPreferencesDependencies
import io.github.stream29.kodex.app.settings.contract.SharedPreferencesHostFeedback
import io.github.stream29.kodex.app.settings.contract.SharedPreferencesLayer
import io.github.stream29.kodex.app.settings.contract.SharedPreferencesOperationFeedback
import io.github.stream29.kodex.app.settings.contract.SharedPreferencesViewModel
import io.github.stream29.kodex.app.settings.contract.createSharedPreferencesViewModel
import io.github.stream29.kodex.cli.settings.SettingsScope
import io.github.stream29.kodex.cli.settings.SettingsSectionId
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationPopupState
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.FrontendToastSeverity
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.CompareAndSetTenantSettingsRequest
import io.github.stream29.kodex.rpc.models.CompareAndSetUserSettingsRequest
import io.github.stream29.kodex.rpc.models.SharedSettingsSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

internal fun createSharedPreferences(
    scope: CoroutineScope,
    rpc: GlobalBusiness,
    settings: RpcGlobalSettings,
    identity: StateFlow<SettingsIdentity>,
    root: () -> ApplicationViewModel,
): SharedPreferencesViewModel =
    createSharedPreferencesViewModel(RpcSharedPreferences(rpc, settings, identity, root), scope)

private class RpcSharedPreferences(
    private val rpc: GlobalBusiness,
    private val settings: RpcGlobalSettings,
    private val identity: StateFlow<SettingsIdentity>,
    private val root: () -> ApplicationViewModel,
) : SharedPreferencesDependencies, SharedPreferencesHostFeedback {
    override val snapshots = settings.sharedSnapshots
    override val providerCatalogs = settings.providerCatalogs
    override val environments = settings.environments
    override val acpClients = settings.acpClients
    override val activeFailureBannerScope: StateFlow<SettingsScope?> = settings.sharedFailureScope(this)

    override fun capture(
        source: SharedPreferencesViewModel,
        scope: SettingsScope?,
    ): SharedPreferencesOperationFeedback = settings.captureSharedFailureReporter(
        adapter = this,
        scope = scope,
        isVisible = { targetScope -> visibleScopeFor(source) == targetScope },
        resolveVisibleScope = { visibleScopeFor(source) },
        showConflictToast = { message ->
            root().toastHost?.show(
                message = message,
                severity = FrontendToastSeverity.Warning,
                key = "shared-settings-conflict:${scope?.name ?: "shared"}",
            )
        },
    )

    private fun visibleScopeFor(source: SharedPreferencesViewModel): SettingsScope? {
        val popup = root().popup.value as? ApplicationPopupState.Settings ?: return null
        val settingsViewModel = popup.viewModel
        if (settingsViewModel.shared !== source || source.state.value.closed) return null
        val nav = settingsViewModel.navigation.value
        if (nav.section != SettingsSectionId.SharedSettings) return null
        return nav.scope
    }

    override suspend fun read(): SharedSettingsSnapshot {
        settings.ensureActive()
        return settings.publishSharedSettings(rpc.getSharedSettings())
    }

    override suspend fun compareAndSet(layer: SharedPreferencesLayer): SharedSettingsSnapshot? {
        settings.ensureActive()
        check(layer.scope == SettingsScope.User || identity.value.role == TenantRole.Owner)
        val receipt = when (layer.scope) {
            SettingsScope.User -> rpc.compareAndSetUserSettings(CompareAndSetUserSettingsRequest(
                expectedRevision = layer.revision, patch = layer.patch,
                rejectedTenantContextDirs = layer.rejected, userCustomContextDirs = layer.directories,
            ))
            SettingsScope.Tenant -> rpc.compareAndSetTenantSettings(CompareAndSetTenantSettingsRequest(
                expectedRevision = layer.revision, patch = layer.patch, tenantContextDirs = layer.directories,
            ))
        }
        return receipt?.let(settings::publishSharedSettings)
    }
}
