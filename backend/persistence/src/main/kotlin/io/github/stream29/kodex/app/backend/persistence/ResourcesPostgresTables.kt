package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.eventbus.postgres.RawJsonbColumnType
import io.github.stream29.kodex.eventbus.postgres.instantWithTimeZone
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.identity.canWriteBy
import io.github.stream29.kodex.identity.isDownwardClosedReference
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
internal fun JdbcTransaction.requireResourceWrite(caller: UserContext, owner: ResourceOwner) {
    require(owner.canWriteBy(caller)) { "Resource is not writable." }
    (connection.connection as Connection).prepareStatement(
        """SELECT tenant_role FROM users WHERE user_id = ? AND tenant_id = ?
           AND deleting_at IS NULL FOR SHARE""",
    ).use { statement ->
        statement.setString(1, caller.userId.value)
        statement.setString(2, caller.tenantId.value)
        statement.executeQuery().use { rows ->
            require(rows.next() && (owner !is ResourceOwner.Tenant || rows.getString(1) == "owner")) {
                "Resource is not writable."
            }
        }
    }
}

internal fun JdbcTransaction.requireEnvironmentBinding(owner: ResourceOwner, environmentId: String) {
    (connection.connection as Connection).prepareStatement(
        """SELECT owner_kind, tenant_id, user_id FROM cloud_environments
           WHERE environment_id = ? AND tenant_id = ? AND revoked_at IS NULL FOR SHARE""",
    ).use { statement ->
        statement.setString(1, environmentId)
        statement.setString(2, owner.dbTenantId)
        statement.executeQuery().use { rows ->
            require(rows.next() && owner.isDownwardClosedReference(
                resourceOwner(rows.getString(1), rows.getString(2), rows.getString(3)),
            )) { "Environment is not available to this resource." }
        }
    }
}
