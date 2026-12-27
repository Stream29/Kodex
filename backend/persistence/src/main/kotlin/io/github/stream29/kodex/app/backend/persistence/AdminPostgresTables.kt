@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.eventbus.postgres.RawJsonbColumnType
import io.github.stream29.kodex.eventbus.postgres.instantWithTimeZone
import java.sql.Connection
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction

internal object CloudAdminAuditLogs : Table("cloud_admin_audit_logs") {
    val auditId = long("audit_id")
    val occurredAt = instantWithTimeZone("occurred_at")
    val sourceIp = text("source_ip")
    val action = text("action")
    val targetType = text("target_type")
    val targetId = text("target_id")
    val outcome = text("outcome")
    val detailJson = registerColumn("detail_json", RawJsonbColumnType())
    override val primaryKey = PrimaryKey(auditId)
}

internal object CloudSystemPolicy : Table("cloud_system_policy") {
    val singleton = bool("singleton")
    val invitationsEnabled = bool("invitations_enabled")
    val updatedAt = instantWithTimeZone("updated_at")
    override val primaryKey = PrimaryKey(singleton)
}

internal fun JdbcTransaction.isInvitationsEnabled(lock: Boolean = false): Boolean {
    val suffix = if (lock) "FOR SHARE" else ""
    return (connection.connection as Connection).prepareStatement(
        "SELECT invitations_enabled FROM cloud_system_policy WHERE singleton IS TRUE $suffix",
    ).use { stmt ->
        stmt.executeQuery().use { rows -> rows.next() && rows.getBoolean(1) }
    }
}

internal fun JdbcTransaction.isTenantActive(tenantId: String, lock: Boolean = false): Boolean {
    val suffix = if (lock) "FOR SHARE" else ""
    return (connection.connection as Connection).prepareStatement(
        "SELECT 1 FROM tenants WHERE tenant_id = ? AND deleting_at IS NULL $suffix",
    ).use { stmt ->
        stmt.setString(1, tenantId)
        stmt.executeQuery().use { it.next() }
    }
}
