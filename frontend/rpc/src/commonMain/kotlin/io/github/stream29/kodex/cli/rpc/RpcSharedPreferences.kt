package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerBrowser
import io.github.stream29.kodex.app.settings.contract.SettingsIdentity
import io.github.stream29.kodex.app.settings.contract.SharedPreferencesDependencies
import io.github.stream29.kodex.app.settings.contract.SharedPreferencesHostFeedback
import io.github.stream29.kodex.app.settings.contract.SharedPreferencesLayer
import io.github.stream29.kodex.app.settings.contract.SharedPreferencesOperationFeedback
import io.github.stream29.kodex.app.settings.contract.SharedPreferencesViewModel
import io.github.stream29.kodex.app.settings.contract.createSharedPreferencesViewModel
import io.github.stream29.kodex.cli.settings.SettingsScope
import io.github.stream29.kodex.cli.settings.SettingsSectionId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationPopupState
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.FrontendToastSeverity
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.CompareAndSetTenantSettingsRequest
import io.github.stream29.kodex.rpc.models.CompareAndSetUserSettingsRequest
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.EnvironmentEntriesResult
import io.github.stream29.kodex.rpc.models.SharedSettingsSnapshot
import kotlinx.coroutines.CancellationException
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
        check(layer.scope == SettingsScope.User || identity.value.role.canManageTenant)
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

    override fun createDirectoryBrowser(
        environmentId: String,
        initialDirectory: String,
    ): DirectoryPickerBrowser {
        settings.ensureActive()
        val caller = identity.value.toUserContext()
        val popup = root().popup.value as? ApplicationPopupState.Settings
            ?: throw CancellationException("Settings popup is not active.")
        val settingsViewModel = popup.viewModel
        val nav = settingsViewModel.navigation.value
        if (settingsViewModel.shared.state.value.closed || nav.section != SettingsSectionId.SharedSettings) {
            throw CancellationException("Shared settings directory picker is not active.")
        }
        val targetScope = nav.scope
        if (targetScope == SettingsScope.Tenant && !caller.role.canManageTenant) {
            throw CancellationException("Tenant settings permission changed.")
        }
        val delegate = RpcDirectoryPickerBrowser(rpc, initialDirectory, environmentId)
        return object : DirectoryPickerBrowser {
            private fun ensureBrowserActive() {
                settings.ensureActive()
                val liveCaller = identity.value.toUserContext()
                if (liveCaller != caller) {
                    throw CancellationException("Settings identity changed.")
                }
                if (targetScope == SettingsScope.Tenant && !liveCaller.role.canManageTenant) {
                    throw CancellationException("Tenant settings permission changed.")
                }
                val livePopup = root().popup.value as? ApplicationPopupState.Settings
                if (livePopup?.viewModel !== settingsViewModel ||
                    settingsViewModel.shared.state.value.closed ||
                    settingsViewModel.navigation.value.section != SettingsSectionId.SharedSettings ||
                    settingsViewModel.navigation.value.scope != targetScope
                ) {
                    throw CancellationException("Shared settings directory picker is no longer active.")
                }
            }

            override suspend fun validate(directory: String): DirectoryValidationResult {
                ensureBrowserActive()
                environmentVisibilityFailure(environmentId, targetScope)?.let { return it }
                val result = delegate.validate(directory)
                ensureBrowserActive()
                environmentVisibilityFailure(environmentId, targetScope)?.let { return it }
                return result
            }

            override suspend fun load(directory: String): EnvironmentEntriesResult {
                ensureBrowserActive()
                environmentVisibilityFailure(environmentId, targetScope)?.let { return it }
                val result = delegate.load(directory)
                ensureBrowserActive()
                environmentVisibilityFailure(environmentId, targetScope)?.let { return it }
                return result
            }
        }
    }

    private fun environmentVisibilityFailure(
        environmentId: String,
        scope: SettingsScope,
    ): DirectoryValidationResult.Failure? {
        if (environmentId.isBlank()) {
            return DirectoryValidationResult.Failure(DirectoryQueryFailure.EnvironmentRequired)
        }
        val env = settings.environments.value.firstOrNull { it.environmentId.value == environmentId }
            ?: return DirectoryValidationResult.Failure(DirectoryQueryFailure.UnknownEnvironment)
        if (env.status == EnvironmentStatus.Revoked) {
            return DirectoryValidationResult.Failure(DirectoryQueryFailure.EnvironmentRevoked)
        }
        val owner = env.owner
        val visible = owner != null &&
            owner != ResourceOwner.Platform &&
            (scope == SettingsScope.User || owner !is ResourceOwner.User)
        return if (visible) null else DirectoryValidationResult.Failure(
            DirectoryQueryFailure.UnknownEnvironment,
            details = "The selected environment is not available for this scope.",
        )
    }

    private fun SettingsIdentity.toUserContext(): UserContext = UserContext(userId, tenantId, role)
}
