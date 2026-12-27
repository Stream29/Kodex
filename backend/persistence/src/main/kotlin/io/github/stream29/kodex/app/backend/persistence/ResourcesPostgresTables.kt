package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.eventbus.postgres.RawJsonbColumnType
import io.github.stream29.kodex.eventbus.postgres.instantWithTimeZone
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.identity.canWriteBy
import io.github.stream29.kodex.identity.isDownwardClosedReference
import io.github.stream29.kodex.identity.resolveResourceScopeTransfer
import java.sql.Connection
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction

internal object TenantSharedSettingsTable : Table("tenant_shared_settings") {
    val tenantId = text("tenant_id")
    val settingsJson = registerColumn("settings_json", RawJsonbColumnType())
    val contextDirsJson = registerColumn("context_dirs_json", RawJsonbColumnType())
    val revision = long("revision")
    val updatedAt = instantWithTimeZone("updated_at")
    override val primaryKey = PrimaryKey(tenantId)
}

internal object UserSharedSettingsTable : Table("user_shared_settings") {
    val userId = text("user_id")
    val settingsJson = registerColumn("settings_json", RawJsonbColumnType())
    val rejectedTenantContextDirsJson = registerColumn("rejected_tenant_context_dirs_json", RawJsonbColumnType())
    val customContextDirsJson = registerColumn("custom_context_dirs_json", RawJsonbColumnType())
    val revision = long("revision")
    val updatedAt = instantWithTimeZone("updated_at")
    override val primaryKey = PrimaryKey(userId)
}

internal object CloudMcpServersTable : Table("cloud_mcp_servers") {
    val serverId = text("server_id")
    val ownerKind = text("owner_kind")
    val tenantId = text("tenant_id")
    val userId = text("user_id").nullable()
    val name = text("name")
    val configJson = registerColumn("config_json", RawJsonbColumnType())
    val oauthStateJson = registerColumn("oauth_state_json", RawJsonbColumnType()).nullable()
    val generation = long("generation")
    val httpEpoch = long("http_epoch").default(0L)
    val createdAt = instantWithTimeZone("created_at")
    val updatedAt = instantWithTimeZone("updated_at")
    override val primaryKey = PrimaryKey(serverId)
}

internal object UserNotificationHooksTable : Table("user_notification_hooks") {
    val hookId = text("hook_id")
    val userId = text("user_id")
    val kind = text("kind")
    val name = text("name")
    val environmentId = text("environment_id")
    val command = text("command")
    val enabled = bool("enabled")
    val createdAt = instantWithTimeZone("created_at")
    val updatedAt = instantWithTimeZone("updated_at")
    override val primaryKey = PrimaryKey(hookId)
}

internal val ResourceOwner.dbKind: String get() = when (this) {
    is ResourceOwner.User -> "user"
    is ResourceOwner.Tenant -> "tenant"
    ResourceOwner.Platform -> "platform"
}

internal val ResourceOwner.dbTenantId: String? get() = when (this) {
    is ResourceOwner.User -> tenantId.value
    is ResourceOwner.Tenant -> tenantId.value
    ResourceOwner.Platform -> null
}

internal val ResourceOwner.dbUserId: String? get() = (this as? ResourceOwner.User)?.userId?.value

internal fun resourceOwner(kind: String, tenantId: String?, userId: String?): ResourceOwner = when {
    kind == "user" && userId != null && tenantId != null -> ResourceOwner.User(UserId(userId), TenantId(tenantId))
    kind == "tenant" && userId == null && tenantId != null -> ResourceOwner.Tenant(TenantId(tenantId))
    kind == "platform" && userId == null && tenantId == null -> ResourceOwner.Platform
    else -> error("Invalid resource ownership columns.")
}

/** Hold membership stable until commit, including across a concurrent role change or removal. */
internal fun JdbcTransaction.requireResourceWrite(
    caller: UserContext,
    owner: ResourceOwner,
    onDenied: () -> Nothing = { throw IllegalArgumentException("Resource is not writable.") },
) {
    if (!owner.canWriteBy(caller)) onDenied()
    (connection.connection as Connection).prepareStatement(
        """SELECT tenant_role FROM users WHERE user_id = ? AND tenant_id = ?
           AND deleting_at IS NULL FOR SHARE""",
    ).use { statement ->
        statement.setString(1, caller.userId.value)
        statement.setString(2, caller.tenantId.value)
        statement.executeQuery().use { rows ->
            if (!rows.next() || (owner is ResourceOwner.Tenant && !tenantRole(rows.getString(1)).canManageTenant)) {
                onDenied()
            }
        }
    }
}

/**
 * Lock the active caller row in `users` (`FOR SHARE`) and return whether the caller still holds
 * [TenantRole.canManageTenant]. Must run before locking any target resource row.
 */
internal fun JdbcTransaction.hasScopeTransferAuthority(caller: UserContext): Boolean {
    if (!caller.role.canManageTenant) return false
    return (connection.connection as Connection).prepareStatement(
        """SELECT tenant_role FROM users WHERE user_id = ? AND tenant_id = ?
           AND deleting_at IS NULL FOR SHARE""",
    ).use { statement ->
        statement.setString(1, caller.userId.value)
        statement.setString(2, caller.tenantId.value)
        statement.executeQuery().use { rows ->
            rows.next() && tenantRole(rows.getString(1)).canManageTenant
        }
    }
}

internal fun JdbcTransaction.requireScopeTransfer(
    caller: UserContext,
    onDenied: () -> Nothing = { rejectBusiness(BusinessErrorCode.FORBIDDEN) },
) {
    if (!hasScopeTransferAuthority(caller)) onDenied()
}

internal fun resolveAuthorizedScopeTransfer(
    caller: UserContext,
    currentOwner: ResourceOwner,
    targetScope: ResourceScope,
    onDenied: () -> Nothing = { rejectBusiness(BusinessErrorCode.FORBIDDEN) },
): ResourceOwner = resolveResourceScopeTransfer(caller, currentOwner, targetScope) ?: onDenied()

internal fun JdbcTransaction.requireEnvironmentBinding(
    owner: ResourceOwner,
    environmentId: String,
    onUnavailable: (String) -> Nothing = { throw IllegalArgumentException(it) },
) {
    if (!isEnvironmentBindingAvailable(owner, environmentId)) {
        onUnavailable("Environment is not available to this resource.")
    }
}

internal fun JdbcTransaction.isEnvironmentBindingAvailable(owner: ResourceOwner, environmentId: String): Boolean =
    (connection.connection as Connection).prepareStatement(
        """SELECT owner_kind, tenant_id, user_id FROM cloud_environments
           WHERE environment_id = ? AND tenant_id = ? AND revoked_at IS NULL FOR SHARE""",
    ).use { statement ->
        statement.setString(1, environmentId)
        statement.setString(2, owner.dbTenantId)
        statement.executeQuery().use { rows ->
            rows.next() && owner.isDownwardClosedReference(
                resourceOwner(rows.getString(1), rows.getString(2), rows.getString(3)),
            )
        }
    }
