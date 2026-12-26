package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.postgres.PostgresErrorKind
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.app.backend.persistence.PostgresUnifiedSettingsStore
import io.github.stream29.kodex.app.backend.persistence.PostgresUserNotificationHookStore
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.backend.http.requireWriteOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow

internal fun CloudBusinessRoutes.registerSettingsDomains(
    admission: CloudAdmission,
    unified: PostgresUnifiedSettingsStore,
    hooks: PostgresUserNotificationHookStore,
) {
    unary(G.getSharedSettings) { _, _ -> admission.read { unified.read(identity.user) } }
    stream(G.getSharedSettingsFlow) { _, _ ->
        val caller = identity.user
        // The two revisions can change on any replica, including via CLI writes.
        flow {
            var seen: Pair<Long, Long>? = null
            while (true) {
                admission.read { unified.readIfChanged(caller, seen) }?.let { snapshot ->
                    emit(snapshot)
                    seen = snapshot.userRevision to snapshot.tenantRevision
                }
                delay(2.seconds)
            }
        }
    }
    unary(G.compareAndSetUserSettings) { _, b ->
        admission.run {
            settingsOutcome {
                unified.compareAndSetUser(
                    identity.user, b.expectedRevision, b.patch, b.rejectedTenantContextDirs, b.userCustomContextDirs,
                )
            }
        }
    }
    unary(G.compareAndSetTenantSettings) { _, b ->
        identity.user.requireWriteOwner(ResourceScope.Tenant)
        admission.run {
            settingsOutcome { unified.compareAndSetTenant(identity.user, b.expectedRevision, b.patch, b.tenantContextDirs) }
        }
    }
    unary(G.listUserNotificationHooks) { _, b -> admission.read { hooks.list(identity.user, b.kind) } }
    unary(G.saveUserNotificationHook) { _, b ->
        admission.run {
            if (b.name.isBlank() || b.command.isBlank()) rejectBusiness(BusinessErrorCode.INVALID_REQUEST)
            settingsOutcome(BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY) {
                hooks.save(identity.user, b.kind, b.name, b.environmentId, b.command, b.enabled, b.hookId)
            }
        }
    }
    unary(G.deleteUserNotificationHook) { _, b -> admission.run { hooks.delete(identity.user, b.hookId) } }
}

internal inline fun <T> settingsOutcome(
    invalid: BusinessErrorCode = BusinessErrorCode.INVALID_SETTINGS,
    call: () -> T,
): T = try {
    call()
} catch (failure: IllegalArgumentException) {
    val classified = classifyGlobalIllegalArgument(failure)
    if (classified !== failure) throw classified
    rejectBusiness(invalid)
} catch (failure: PostgresFailure) {
    if (failure.kind != PostgresErrorKind.UniqueViolation) throw failure
    rejectBusiness(BusinessErrorCode.RESOURCE_NAME_CONFLICT)
}
