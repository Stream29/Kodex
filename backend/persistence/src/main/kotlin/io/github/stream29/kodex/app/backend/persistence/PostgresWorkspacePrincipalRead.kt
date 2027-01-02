package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import java.sql.Connection
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Reads the current active, non-deleting [UserContext] (`tenantId`, `userId`, live `TenantRole`)
 * for [owner] directly from primary PostgreSQL (`users` joined with `tenants`, both
 * `deleting_at IS NULL`) without reading `password_hash` or any credential table (§2.6, §4.1–4.3).
 *
 * Fails closed with [IllegalStateException] if executed against a standby/recovery connection
 * (`pg_is_in_recovery()`), and returns `null` when either the user or tenant is missing, deleting,
 * duplicated, or carries an unrecognized role.
 */
public suspend fun PostgresDatabase.readActivePrimaryWorkspacePrincipal(
    owner: ProjectionOwner,
    dispatcher: CoroutineDispatcher = ioDispatcher,
): UserContext? {
    currentCoroutineContext().ensureActive()
    return suspendTransaction(dispatcher) {
        val jdbc = connection.connection as Connection
        jdbc.prepareStatement(SelectActivePrimaryWorkspacePrincipalSql).use { stmt ->
            stmt.setString(1, owner.tenantId.value)
            stmt.setString(2, owner.ownerUserId.value)
            stmt.executeQuery().use { rows ->
                if (!rows.next()) return@suspendTransaction null
                val inRecovery = rows.getBoolean(1)
                if (rows.wasNull() || inRecovery) {
                    throw IllegalStateException(
                        "Workspace authoritative principal read requires a primary PostgreSQL connection " +
                            "(pg_is_in_recovery=$inRecovery).",
                    )
                }
                val tenantId = rows.getString(2) ?: return@suspendTransaction null
                val userId = rows.getString(3) ?: return@suspendTransaction null
                val rawRole = rows.getString(4) ?: return@suspendTransaction null
                val parsedRole = parseWorkspaceTenantRoleOrNull(rawRole) ?: return@suspendTransaction null
                if (rows.next()) return@suspendTransaction null
                if (tenantId != owner.tenantId.value || userId != owner.ownerUserId.value) {
                    return@suspendTransaction null
                }
                UserContext(
                    userId = UserId(userId),
                    tenantId = TenantId(tenantId),
                    role = parsedRole,
                )
            }
        }
    }
}

private fun parseWorkspaceTenantRoleOrNull(raw: String): TenantRole? = when (raw) {
    "owner" -> TenantRole.Owner
    "admin" -> TenantRole.Admin
    "member" -> TenantRole.Member
    else -> null
}

private const val SelectActivePrimaryWorkspacePrincipalSql: String = """
    SELECT
        pg_catalog.pg_is_in_recovery(),
        u.tenant_id,
        u.user_id,
        u.tenant_role
    FROM users AS u
    JOIN tenants AS t
      ON t.tenant_id = u.tenant_id
     AND t.deleting_at IS NULL
    WHERE u.tenant_id = ?
      AND u.user_id = ?
      AND u.deleting_at IS NULL
"""
