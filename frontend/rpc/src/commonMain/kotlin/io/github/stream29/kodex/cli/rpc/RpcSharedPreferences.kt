package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.app.settings.contract.SharedPreferencesDependencies
import io.github.stream29.kodex.app.settings.contract.SharedPreferencesLayer
import io.github.stream29.kodex.app.settings.contract.SharedPreferencesViewModel
import io.github.stream29.kodex.app.settings.contract.SettingsIdentity
import io.github.stream29.kodex.identity.TenantRole
import kotlinx.coroutines.flow.StateFlow
import io.github.stream29.kodex.app.settings.contract.createSharedPreferencesViewModel
import io.github.stream29.kodex.cli.settings.SettingsScope
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.CompareAndSetTenantSettingsRequest
import io.github.stream29.kodex.rpc.models.CompareAndSetUserSettingsRequest
import io.github.stream29.kodex.rpc.models.SharedSettingsSnapshot
import kotlinx.coroutines.CoroutineScope

internal fun createSharedPreferences(
    scope: CoroutineScope,
    rpc: GlobalBusiness,
    settings: RpcGlobalSettings,
    identity: StateFlow<SettingsIdentity>,
): SharedPreferencesViewModel = createSharedPreferencesViewModel(RpcSharedPreferences(rpc, settings, identity), scope)

private class RpcSharedPreferences(
    private val rpc: GlobalBusiness,
    private val settings: RpcGlobalSettings,
    private val identity: StateFlow<SettingsIdentity>,
) : SharedPreferencesDependencies {
    override val snapshots = settings.sharedSnapshots
    override val providerCatalogs = settings.providerCatalogs
    override val environments = settings.environments
    override val acpClients = settings.acpClients

    override suspend fun read(): SharedSettingsSnapshot {
        settings.ensureActive()
        return rpc.getSharedSettings()
    }

    override suspend fun compareAndSet(layer: SharedPreferencesLayer): SharedSettingsSnapshot? {
        settings.ensureActive()
        check(layer.scope == SettingsScope.User || identity.value.role == TenantRole.Owner)
        return when (layer.scope) {
            SettingsScope.User -> rpc.compareAndSetUserSettings(CompareAndSetUserSettingsRequest(
                expectedRevision = layer.revision, patch = layer.patch,
                rejectedTenantContextDirs = layer.rejected, userCustomContextDirs = layer.directories,
            ))
            SettingsScope.Tenant -> rpc.compareAndSetTenantSettings(CompareAndSetTenantSettingsRequest(
                expectedRevision = layer.revision, patch = layer.patch, tenantContextDirs = layer.directories,
            ))
        }
    }
}
