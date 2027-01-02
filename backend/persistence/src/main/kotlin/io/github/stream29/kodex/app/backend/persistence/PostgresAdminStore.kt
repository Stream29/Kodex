@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.backend.persistence

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.admin.contract.AdminAcceptedResponse
import io.github.stream29.kodex.admin.contract.AdminAuditActions
import io.github.stream29.kodex.admin.contract.AdminAuditLogRecord
import io.github.stream29.kodex.admin.contract.AdminAuditOutcome
import io.github.stream29.kodex.admin.contract.AdminAuditTargetType
import io.github.stream29.kodex.admin.contract.AdminBrowserSessionRecord
import io.github.stream29.kodex.admin.contract.AdminDeviceTokenRecord
import io.github.stream29.kodex.admin.contract.AdminEnvironmentRecord
import io.github.stream29.kodex.admin.contract.AdminErrorCode
import io.github.stream29.kodex.admin.contract.AdminInvitationRecord
import io.github.stream29.kodex.admin.contract.AdminPage
import io.github.stream29.kodex.admin.contract.AdminRoleDecision
import io.github.stream29.kodex.admin.contract.AdminSystemPolicy
import io.github.stream29.kodex.admin.contract.AdminTenantDetail
import io.github.stream29.kodex.admin.contract.AdminTenantResourceCounts
import io.github.stream29.kodex.admin.contract.AdminTenantSummary
import io.github.stream29.kodex.admin.contract.AdminUserDetail
import io.github.stream29.kodex.admin.contract.AdminUserStatus
import io.github.stream29.kodex.admin.contract.AdminUserSummary
import io.github.stream29.kodex.admin.contract.canIssueAdminOwnerInvite
import io.github.stream29.kodex.admin.contract.evaluateAdminRoleChange
import io.github.stream29.kodex.admin.contract.evaluateAdminUserDeletion
import io.github.stream29.kodex.admin.contract.sanitizeAuditDetail
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresTransactionIsolation
import io.github.stream29.kodex.agentstorage.postgres.PostgresErrorKind
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.agentsession.postgres.currentProjectionChanges
import io.github.stream29.kodex.agentsession.postgres.withProjectionChanges
import io.github.stream29.kodex.app.backend.persistence.schema.KodexPersistenceVersionSpec
import io.github.stream29.kodex.app.backend.persistence.schema.ObservedSchemaVersion
import io.github.stream29.kodex.app.backend.persistence.schema.SchemaVersionGateResult
import io.github.stream29.kodex.app.backend.persistence.schema.SchemaVersionRejectionReason
import io.github.stream29.kodex.app.backend.persistence.schema.verifyRuntimeSchemaVersion
import io.github.stream29.kodex.app.backend.persistence.schema.withBuiltinSearchPath
import io.github.stream29.kodex.auth.RemovalFence
import io.github.stream29.kodex.auth.TenantDeletionStep
import io.github.stream29.kodex.auth.canAcceptTenantMutation
import io.github.stream29.kodex.auth.evaluateTenantDeletionStep
import io.github.stream29.kodex.backend.http.credentialFailure
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.eventbus.postgres.quotePostgresIdentifier
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.rpc.models.LoginIdentity
import io.github.stream29.kodex.rpc.models.normalizeDisplayName
import io.github.stream29.kodex.rpc.models.parseLoginIdentity
import io.github.stream29.kodex.scheduler.postgres.hintAfterCommit
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import java.sql.Connection
import java.sql.ResultSet
import java.time.OffsetDateTime
import java.time.ZoneOffset
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant
import kotlin.time.toJavaInstant
import kotlin.time.toKotlinInstant
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction

private val adminStoreLogger = KotlinLogging.logger {}
private val AuditJson: Json = Json { ignoreUnknownKeys = true }
private const val ReadOnlySnapshotSql: String =
    "SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY"

public class AdminOperationException(
    public val code: AdminErrorCode,
    override val message: String,
) : RuntimeException(message)

public data class AdminAuditContext(
    public val sourceIp: String,
    public val action: String,
    public val targetType: AdminAuditTargetType,
    public val targetId: String,
)

public data class AdminTenantDeletionBeginResult(
    public val response: AdminAcceptedResponse,
    public val affectedUserIds: Set<UserId>,
    public val revokedEnvironmentIds: List<EnvironmentId>,
    public val revokedTokenIds: List<String>,
    public val revokedSessionCount: Long,
    public val deletedInvitationCount: Long,
)

public data class AdminTenantDeletionFinishResult(
    public val tenantId: TenantId,
    public val hadProviders: Boolean,
    public val hadMcpServers: Boolean,
    public val hadAcpConfigs: Boolean,
    public val hadEnvironments: Boolean,
)

public data class AdminUserRoleChangeResult(
    public val user: AdminUserSummary,
    public val demotedOwnerId: UserId?,
)

public data class AdminUserDeletionBeginResult(
    public val response: AdminAcceptedResponse,
    public val fence: RemovalFence,
)

public data class AdminEnvironmentRevokeResult(
    public val revoked: Boolean,
    public val environmentId: EnvironmentId,
    public val ownerUserId: UserId?,
    public val revokedTokenIds: List<String>,
)

public data class AdminDeviceTokenRevokeResult(
    public val revoked: Boolean,
    public val tokenId: String,
    public val userId: UserId?,
    public val boundEnvironmentId: EnvironmentId?,
    public val revokedSessionCount: Long,
)

public data class AdminBrowserSessionRevokeResult(
    public val revoked: Boolean,
    public val sessionIdHash: String,
    public val userId: UserId?,
)

public data class AdminAgentOwnership(
    public val tenantId: TenantId,
    public val ownerUserId: UserId,
)

public data class AdminSystemCounts(
    public val schemaVersion: String,
    public val invitationsEnabled: Boolean,
    public val tenantCount: Long,
    public val deletingTenantCount: Long,
    public val activeUserCount: Long,
    public val deletingUserCount: Long,
    public val activeDeviceTokenCount: Long,
    public val activeSessionCount: Long,
    public val pendingInvitationCount: Long,
    public val totalEnvironmentCount: Long,
)

internal fun insertAdminAuditLogTx(
    tx: JdbcTransaction,
    sourceIp: String,
    action: String,
    targetType: String,
    targetId: String,
    outcome: String,
    rawDetail: Map<String, String> = emptyMap(),
    now: Instant = Clock.System.now(),
): Long {
    val safeDetail = buildJsonObject {
        for ((k, v) in sanitizeAuditDetail(action, rawDetail)) put(k, v)
    }
    val safeIp = sourceIp.trim().ifEmpty { "unknown" }.take(128)
    val safeTargetId = targetId.filterNot { it.isISOControl() }.take(256)
    val conn = tx.connection.connection as Connection
    return conn.prepareStatement(
        """INSERT INTO cloud_admin_audit_logs
           (occurred_at, source_ip, action, target_type, target_id, outcome, detail_json)
           VALUES (?, ?, ?, ?, ?, ?, ?::jsonb)
           RETURNING audit_id""",
    ).use { stmt ->
        stmt.setObject(1, now.toOffsetDateTime())
        stmt.setString(2, safeIp)
        stmt.setString(3, action)
        stmt.setString(4, targetType)
        stmt.setString(5, safeTargetId)
        stmt.setString(6, outcome)
        stmt.setString(7, AuditJson.encodeToString(JsonObject.serializer(), safeDetail))
        stmt.executeQuery().use { rows ->
            check(rows.next()) { "Missing audit_id from INSERT INTO cloud_admin_audit_logs" }
            rows.getLong(1)
        }
    }
}

/**
 * Marks a locked user row as deleting when [existing] is `null`, then clears its email challenges
 * in the caller's transaction.
 *
 * [existing] must come solely from the locked row for [userId] in the caller's tenant.
 * [authorizeAndTimestamp] runs only when [existing] is `null` and may only return a timestamp for
 * that same locked and authorized target; missing or cross-tenant targets must be rejected.
 */
internal fun JdbcTransaction.markLockedUserDeleting(
    userId: UserId,
    existing: Instant?,
    authorizeAndTimestamp: () -> Instant,
): Instant {
    val deletingAt = existing ?: run {
        val now = authorizeAndTimestamp()
        val conn = connection.connection as Connection
        conn.prepareStatement(
            "UPDATE users SET deleting_at = ? WHERE user_id = ? AND deleting_at IS NULL RETURNING deleting_at",
        ).use { stmt ->
            stmt.setObject(1, now.toOffsetDateTime())
            stmt.setString(2, userId.value)
            stmt.executeQuery().use { rs ->
                check(rs.next())
                rs.getInstant("deleting_at")
            }
        }
    }
    deleteEmailChallengesForUser(userId)
    return deletingAt
}

private fun AdminAuditTargetType.dbValue(): String = when (this) {
    AdminAuditTargetType.Tenant -> "tenant"
    AdminAuditTargetType.User -> "user"
    AdminAuditTargetType.Invitation -> "invitation"
    AdminAuditTargetType.Environment -> "environment"
    AdminAuditTargetType.DeviceToken -> "device_token"
    AdminAuditTargetType.BrowserSession -> "browser_session"
    AdminAuditTargetType.Policy -> "policy"
    AdminAuditTargetType.AdminSession -> "admin_session"
}

private fun auditTargetTypeFromDb(value: String): AdminAuditTargetType = when (value) {
    "tenant" -> AdminAuditTargetType.Tenant
    "user" -> AdminAuditTargetType.User
    "invitation" -> AdminAuditTargetType.Invitation
    "environment" -> AdminAuditTargetType.Environment
    "device_token" -> AdminAuditTargetType.DeviceToken
    "browser_session" -> AdminAuditTargetType.BrowserSession
    "policy" -> AdminAuditTargetType.Policy
    "admin_session" -> AdminAuditTargetType.AdminSession
    else -> error("Unknown audit target_type: '$value'")
}

private fun AdminAuditOutcome.dbValue(): String = when (this) {
    AdminAuditOutcome.Succeeded -> "succeeded"
    AdminAuditOutcome.Accepted -> "accepted"
    AdminAuditOutcome.Rejected -> "rejected"
    AdminAuditOutcome.Failed -> "failed"
}

private fun auditOutcomeFromDb(value: String): AdminAuditOutcome = when (value) {
    "succeeded" -> AdminAuditOutcome.Succeeded
    "accepted" -> AdminAuditOutcome.Accepted
    "rejected" -> AdminAuditOutcome.Rejected
    "failed" -> AdminAuditOutcome.Failed
    else -> error("Unknown audit outcome: '$value'")
}

private fun Instant.toOffsetDateTime(): OffsetDateTime = toJavaInstant().atOffset(ZoneOffset.UTC)
private fun ResultSet.getInstantOrNull(column: String): Instant? =
    getObject(column, OffsetDateTime::class.java)?.toInstant()?.toKotlinInstant()
private fun ResultSet.getInstant(column: String): Instant =
    checkNotNull(getInstantOrNull(column)) { "Expected non-null TIMESTAMPTZ column '$column'" }

/**
 * Confirms deletion of a fenced `tenants` row (`deleting_at == expectedDeletingAt`) inside the
 * caller's active transaction and marks the tenant (its resource lane and all personal lanes) as
 * confirmed-deleted on the active [io.github.stream29.kodex.agentsession.postgres.ProjectionTransactionChanges]
 * collector (`markTenantDeleted`), relying on PostgreSQL `ON DELETE CASCADE` without
 * auto-provisioning lanes or flushing early (§2.1, §2.3, U07).
 *
 * Returns `true` iff the fenced `tenants` row was deleted; returns `false` without marking deleted
 * when the fence did not match. Fails closed if `projection_lane` flush has already started or if no
 * transaction collector is bound.
 */
public fun JdbcTransaction.deleteFencedTenantAndMarkProjectionDeleted(
    tenantId: TenantId,
    expectedDeletingAt: Instant,
): Boolean {
    val collector = currentProjectionChanges()
    collector.assertBeforeLaneFlush("deleteFencedTenantAndMarkProjectionDeleted")
    val conn = connection.connection as Connection
    val deleted = conn.prepareStatement(
        "DELETE FROM tenants WHERE tenant_id = ? AND deleting_at = ?",
    ).use { stmt ->
        stmt.setString(1, tenantId.value)
        stmt.setObject(2, expectedDeletingAt.toOffsetDateTime())
        stmt.executeUpdate()
    }
    if (deleted == 0) return false
    check(deleted == 1) { "Expected at most one deleted tenant row for $tenantId, got $deleted." }
    collector.markTenantDeleted(tenantId)
    return true
}

/**
 * Transactional admin persistence store operating directly on [JdbcTransaction] primitives
 * without forging a business [io.github.stream29.kodex.identity.UserContext].
 */
public class PostgresAdminStore(
    private val database: PostgresDatabase,
    private val clock: Clock = Clock.System,
) {
    private val tokens = PostgresAuthTokenStore(database, clock)

    public suspend fun recordAudit(
        context: AdminAuditContext,
        outcome: AdminAuditOutcome,
        detail: Map<String, String> = emptyMap(),
    ): Long = database.suspendTransaction {
        insertAdminAuditLogTx(
            tx = this,
            sourceIp = context.sourceIp,
            action = context.action,
            targetType = context.targetType.dbValue(),
            targetId = context.targetId,
            outcome = outcome.dbValue(),
            rawDetail = detail,
            now = clock.now(),
        )
    }

    public suspend fun listAuditLogs(
        from: Instant?,
        to: Instant?,
        action: String?,
        targetType: AdminAuditTargetType?,
        targetId: String?,
        outcome: AdminAuditOutcome?,
        limit: Int,
        offset: Int,
    ): AdminPage<AdminAuditLogRecord> = readOnlySnapshot {
        val conn = connection.connection as Connection
        val clauses = mutableListOf<String>()
        val params = mutableListOf<Any>()
        if (from != null) {
            clauses += "occurred_at >= ?"
            params += from.toOffsetDateTime()
        }
        if (to != null) {
            clauses += "occurred_at <= ?"
            params += to.toOffsetDateTime()
        }
        action?.trim()?.takeIf { it.isNotEmpty() }?.let {
            clauses += "action = ?"
            params += it
        }
        if (targetType != null) {
            clauses += "target_type = ?"
            params += targetType.dbValue()
        }
        targetId?.trim()?.takeIf { it.isNotEmpty() }?.let {
            clauses += "target_id = ?"
            params += it
        }
        if (outcome != null) {
            clauses += "outcome = ?"
            params += outcome.dbValue()
        }
        val whereSql = if (clauses.isEmpty()) "" else "WHERE " + clauses.joinToString(" AND ")
        val total = conn.prepareStatement("SELECT count(*) FROM cloud_admin_audit_logs $whereSql").use { stmt ->
            params.forEachIndexed { idx, value -> stmt.setObject(idx + 1, value) }
            stmt.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
        }
        val items = conn.prepareStatement(
            """SELECT audit_id, occurred_at, source_ip, action, target_type, target_id, outcome, detail_json::text AS detail_text
               FROM cloud_admin_audit_logs $whereSql
               ORDER BY occurred_at DESC, audit_id DESC
               LIMIT ? OFFSET ?""",
        ).use { stmt ->
            params.forEachIndexed { idx, value -> stmt.setObject(idx + 1, value) }
            stmt.setInt(params.size + 1, limit)
            stmt.setInt(params.size + 2, offset)
            stmt.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        val detailText = rs.getString("detail_text") ?: "{}"
                        val detail = runCatching {
                            AuditJson.decodeFromString(JsonObject.serializer(), detailText)
                        }.getOrDefault(JsonObject(emptyMap()))
                        add(
                            AdminAuditLogRecord(
                                auditId = rs.getLong("audit_id"),
                                occurredAt = rs.getInstant("occurred_at"),
                                sourceIp = rs.getString("source_ip"),
                                action = rs.getString("action"),
                                targetType = auditTargetTypeFromDb(rs.getString("target_type")),
                                targetId = rs.getString("target_id"),
                                outcome = auditOutcomeFromDb(rs.getString("outcome")),
                                detail = detail,
                            ),
                        )
                    }
                }
            }
        }
        AdminPage(items, total, limit, offset)
    }

    public suspend fun getSystemPolicy(): AdminSystemPolicy = database.suspendTransaction {
        val conn = connection.connection as Connection
        conn.prepareStatement(
            "SELECT invitations_enabled, updated_at FROM cloud_system_policy WHERE singleton IS TRUE",
        ).use { stmt ->
            stmt.executeQuery().use { rs ->
                check(rs.next()) { "Missing singleton cloud_system_policy row." }
                AdminSystemPolicy(rs.getBoolean("invitations_enabled"), rs.getInstant("updated_at"))
            }
        }
    }

    public suspend fun updateSystemPolicy(
        invitationsEnabled: Boolean,
        sourceIp: String,
    ): AdminSystemPolicy = database.suspendTransaction {
        val now = clock.now()
        val conn = connection.connection as Connection
        val previous = conn.prepareStatement(
            "SELECT invitations_enabled FROM cloud_system_policy WHERE singleton IS TRUE FOR UPDATE",
        ).use { stmt ->
            stmt.executeQuery().use { rs ->
                check(rs.next()) { "Missing singleton cloud_system_policy row." }
                rs.getBoolean(1)
            }
        }
        conn.prepareStatement(
            "UPDATE cloud_system_policy SET invitations_enabled = ?, updated_at = ? WHERE singleton IS TRUE",
        ).use { stmt ->
            stmt.setBoolean(1, invitationsEnabled)
            stmt.setObject(2, now.toOffsetDateTime())
            check(stmt.executeUpdate() == 1)
        }
        insertAdminAuditLogTx(
            tx = this,
            sourceIp = sourceIp,
            action = AdminAuditActions.PolicyUpdate,
            targetType = AdminAuditTargetType.Policy.dbValue(),
            targetId = "system",
            outcome = AdminAuditOutcome.Succeeded.dbValue(),
            rawDetail = mapOf(
                "previousInvitationsEnabled" to previous.toString(),
                "invitationsEnabled" to invitationsEnabled.toString(),
            ),
            now = now,
        )
        AdminSystemPolicy(invitationsEnabled, now)
    }

    /**
     * Reads global admin system counts in a single `REPEATABLE READ, READ ONLY` snapshot after
     * verifying exact required PostgreSQL schema version `D` (not application version `A`) via
     * [verifyRuntimeSchemaVersion]. Returns `null` for the entire group on wrong database/schema,
     * maintenance mode, structural/ACL/row corruption, or incomplete data while preserving
     * coroutine cancellation.
     */
    public suspend fun readSystemCounts(): AdminSystemCounts? = try {
        readOnlySnapshot {
            val conn = connection.connection as Connection
            val quotedSchema = quotePostgresIdentifier(database.schema)
            conn.createStatement().use { stmt ->
                stmt.execute("LOCK TABLE $quotedSchema.schema_version IN ACCESS SHARE MODE")
            }
            val versionResult = verifyRuntimeSchemaVersion(
                connection = conn,
                targetSchema = database.schema,
                expectedDatabase = database.config.database,
                spec = KodexPersistenceVersionSpec.current(),
                verifyAcl = true,
            )
            val verifiedSchemaVersion = when (versionResult) {
                is SchemaVersionGateResult.Matched -> when (val observed = versionResult.observed) {
                    is ObservedSchemaVersion.SemVer -> observed.version.canonical
                    ObservedSchemaVersion.Legacy33,
                    is ObservedSchemaVersion.LegacyInteger,
                    -> return@readOnlySnapshot null
                }
                is SchemaVersionGateResult.Rejected -> {
                    // In L0/L1 transition states (legacy33 schema_version = 33), return null for the
                    // entire AdminSystemCounts group without fabricating final schema version D (§2 L16).
                    if (versionResult.reason == SchemaVersionRejectionReason.LEGACY_LAYOUT_REJECTED_AT_RUNTIME) {
                        adminStoreLogger.debug { versionResult.formatMessage() }
                    } else {
                        adminStoreLogger.warn { versionResult.formatMessage() }
                    }
                    return@readOnlySnapshot null
                }
            }
            conn.withBuiltinSearchPath {
                val invitationsEnabled = readStrictSingletonInvitationsEnabled(conn, quotedSchema)
                    ?: return@withBuiltinSearchPath null

                conn.createStatement().use { stmt ->
                    stmt.executeQuery(
                        """SELECT
                               (SELECT pg_catalog.count(*) FROM $quotedSchema.tenants),
                               (SELECT pg_catalog.count(*) FROM $quotedSchema.tenants WHERE deleting_at IS NOT NULL),
                               (SELECT pg_catalog.count(*) FROM $quotedSchema.users WHERE deleting_at IS NULL),
                               (SELECT pg_catalog.count(*) FROM $quotedSchema.users WHERE deleting_at IS NOT NULL),
                               (SELECT pg_catalog.count(*) FROM $quotedSchema.cloud_device_tokens WHERE revoked_at IS NULL AND (expires_at IS NULL OR expires_at > pg_catalog.now())),
                               (SELECT pg_catalog.count(*) FROM $quotedSchema.cloud_browser_sessions WHERE revoked_at IS NULL AND expires_at > pg_catalog.now()),
                               (SELECT pg_catalog.count(*) FROM $quotedSchema.tenant_invitations WHERE accepted_at IS NULL AND expires_at > pg_catalog.now()),
                               (SELECT pg_catalog.count(*) FROM $quotedSchema.cloud_environments)""",
                    ).use { rs ->
                        if (!rs.next()) return@withBuiltinSearchPath null
                        val tenantCount = rs.readNonNegativeLongOrNull(1) ?: return@withBuiltinSearchPath null
                        val deletingTenantCount = rs.readNonNegativeLongOrNull(2) ?: return@withBuiltinSearchPath null
                        val activeUserCount = rs.readNonNegativeLongOrNull(3) ?: return@withBuiltinSearchPath null
                        val deletingUserCount = rs.readNonNegativeLongOrNull(4) ?: return@withBuiltinSearchPath null
                        val activeDeviceTokenCount = rs.readNonNegativeLongOrNull(5) ?: return@withBuiltinSearchPath null
                        val activeSessionCount = rs.readNonNegativeLongOrNull(6) ?: return@withBuiltinSearchPath null
                        val pendingInvitationCount = rs.readNonNegativeLongOrNull(7) ?: return@withBuiltinSearchPath null
                        val totalEnvironmentCount = rs.readNonNegativeLongOrNull(8) ?: return@withBuiltinSearchPath null
                        if (rs.next()) return@withBuiltinSearchPath null
                        AdminSystemCounts(
                            schemaVersion = verifiedSchemaVersion,
                            invitationsEnabled = invitationsEnabled,
                            tenantCount = tenantCount,
                            deletingTenantCount = deletingTenantCount,
                            activeUserCount = activeUserCount,
                            deletingUserCount = deletingUserCount,
                            activeDeviceTokenCount = activeDeviceTokenCount,
                            activeSessionCount = activeSessionCount,
                            pendingInvitationCount = pendingInvitationCount,
                            totalEnvironmentCount = totalEnvironmentCount,
                        )
                    }
                }
            }
        }
    } catch (ce: CancellationException) {
        throw ce
    } catch (handoff: StorageHandoff) {
        throw handoff
    } catch (failure: Exception) {
        adminStoreLogger.warn(credentialFailure("Reading admin system counts", failure)) {
            "Failed to read admin system counts."
        }
        null
    }

    public suspend fun listTenants(
        query: String?,
        includeDeleting: Boolean,
        limit: Int,
        offset: Int,
    ): AdminPage<AdminTenantSummary> = readOnlySnapshot {
        val conn = connection.connection as Connection
        val clauses = mutableListOf<String>()
        val params = mutableListOf<Any>()
        if (!includeDeleting) clauses += "t.deleting_at IS NULL"
        query?.trim()?.takeIf { it.isNotEmpty() }?.let { q ->
            val like = "%${escapeLike(q)}%"
            clauses += "(t.tenant_id ILIKE ? ESCAPE '\\' OR t.name ILIKE ? ESCAPE '\\')"
            params += like
            params += like
        }
        val whereSql = if (clauses.isEmpty()) "" else "WHERE " + clauses.joinToString(" AND ")
        val total = conn.prepareStatement("SELECT count(*) FROM tenants t $whereSql").use { stmt ->
            params.forEachIndexed { idx, value -> stmt.setObject(idx + 1, value) }
            stmt.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
        }
        val items = conn.prepareStatement(
            """SELECT t.tenant_id, t.name, t.created_at, t.updated_at, t.deleting_at,
                      count(u.user_id) FILTER (WHERE u.deleting_at IS NULL) AS active_members,
                      count(u.user_id) FILTER (WHERE u.deleting_at IS NOT NULL) AS deleting_members,
                      o.user_id AS owner_user_id,
                      o.username AS owner_username,
                      o.display_name AS owner_display_name
               FROM tenants t
               LEFT JOIN users u ON u.tenant_id = t.tenant_id
               LEFT JOIN users o ON o.tenant_id = t.tenant_id AND o.tenant_role = 'owner' AND o.deleting_at IS NULL
               $whereSql
               GROUP BY t.tenant_id, t.name, t.created_at, t.updated_at, t.deleting_at, o.user_id, o.username, o.display_name
               ORDER BY t.created_at DESC, t.tenant_id ASC
               LIMIT ? OFFSET ?""",
        ).use { stmt ->
            params.forEachIndexed { idx, value -> stmt.setObject(idx + 1, value) }
            stmt.setInt(params.size + 1, limit)
            stmt.setInt(params.size + 2, offset)
            stmt.executeQuery().use { rs ->
                buildList { while (rs.next()) add(rs.readTenantSummary()) }
            }
        }
        AdminPage(items, total, limit, offset)
    }

    public suspend fun getTenantDetail(tenantId: TenantId): AdminTenantDetail? = readOnlySnapshot {
        val conn = connection.connection as Connection
        val summary = conn.prepareStatement(
            """SELECT t.tenant_id, t.name, t.created_at, t.updated_at, t.deleting_at,
                      count(u.user_id) FILTER (WHERE u.deleting_at IS NULL) AS active_members,
                      count(u.user_id) FILTER (WHERE u.deleting_at IS NOT NULL) AS deleting_members,
                      o.user_id AS owner_user_id,
                      o.username AS owner_username,
                      o.display_name AS owner_display_name
               FROM tenants t
               LEFT JOIN users u ON u.tenant_id = t.tenant_id
               LEFT JOIN users o ON o.tenant_id = t.tenant_id AND o.tenant_role = 'owner' AND o.deleting_at IS NULL
               WHERE t.tenant_id = ?
               GROUP BY t.tenant_id, t.name, t.created_at, t.updated_at, t.deleting_at, o.user_id, o.username, o.display_name""",
        ).use { stmt ->
            stmt.setString(1, tenantId.value)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.readTenantSummary() else null }
        } ?: return@readOnlySnapshot null
        val members = conn.prepareStatement(
            """SELECT u.user_id, u.tenant_id, t.name AS tenant_name, u.username, u.display_name, u.tenant_role,
                      u.deleting_at, u.created_at, u.password_updated_at
               FROM users u JOIN tenants t ON t.tenant_id = u.tenant_id
               WHERE u.tenant_id = ?
               ORDER BY u.created_at ASC, u.username ASC""",
        ).use { stmt ->
            stmt.setString(1, tenantId.value)
            stmt.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.readUserSummary()) } }
        }
        var pendingInvitations = 0L
        val invitations = conn.prepareStatement(
            """SELECT invite_id, tenant_id, role, invited_by, expires_at, accepted_at, accepted_user_id, created_at,
                      (accepted_at IS NULL AND expires_at > now()) AS is_pending
               FROM tenant_invitations WHERE tenant_id = ?
               ORDER BY created_at DESC, invite_id ASC""",
        ).use { stmt ->
            stmt.setString(1, tenantId.value)
            stmt.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        add(rs.readInvitationRecord())
                        if (rs.getBoolean("is_pending")) pendingInvitations++
                    }
                }
            }
        }
        val counts = conn.prepareStatement(
            """SELECT
                   (SELECT count(*) FROM cloud_environments WHERE tenant_id = ?),
                   (SELECT count(*) FROM cloud_providers WHERE tenant_id = ?),
                   (SELECT count(*) FROM cloud_mcp_servers WHERE tenant_id = ?),
                   (SELECT count(*) FROM acp_client_configs WHERE tenant_id = ?),
                   (SELECT count(*) FROM agents WHERE tenant_id = ?)""",
        ).use { stmt ->
            repeat(5) { stmt.setString(it + 1, tenantId.value) }
            stmt.executeQuery().use { rs ->
                check(rs.next())
                AdminTenantResourceCounts(
                    environments = rs.getLong(1),
                    providers = rs.getLong(2),
                    mcpServers = rs.getLong(3),
                    acpConfigs = rs.getLong(4),
                    agents = rs.getLong(5),
                    pendingInvitations = pendingInvitations,
                )
            }
        }
        AdminTenantDetail(summary, members, invitations, counts)
    }

    public suspend fun createTenantWithDirectOwner(
        tenantName: String,
        ownerUsername: String,
        ownerDisplayName: String,
        passwordHash: String,
        sourceIp: String,
    ): AdminTenantSummary {
        val trimmedName = tenantName.trim()
        if (trimmedName.isEmpty() || '\u0000' in tenantName) {
            throw AdminOperationException(AdminErrorCode.InvalidRequest, "Tenant name must not be blank.")
        }
        val canonicalUsername = (parseLoginIdentity(ownerUsername) as? LoginIdentity.Username)?.value
            ?: throw AdminOperationException(
                AdminErrorCode.InvalidRequest,
                "Username must be 1-64 lowercase ASCII characters ([a-z0-9][a-z0-9._-]{0,63}) and not a UUID.",
            )
        val normalizedDisplay = normalizeDisplayName(ownerDisplayName)
            ?: throw AdminOperationException(
                AdminErrorCode.InvalidRequest,
                "Display name must not be empty or contain control characters.",
            )
        return try {
            database.suspendTransaction {
                val now = clock.now()
                val nowOffset = now.toOffsetDateTime()
                val conn = connection.connection as Connection
                val tenantId = conn.prepareStatement(
                    """INSERT INTO tenants (name, created_at, updated_at)
                       VALUES (?, ?, ?)
                       RETURNING tenant_id""",
                ).use { stmt ->
                    stmt.setString(1, trimmedName)
                    stmt.setObject(2, nowOffset)
                    stmt.setObject(3, nowOffset)
                    stmt.executeQuery().use { rs ->
                        check(rs.next()) { "Missing tenant_id from INSERT INTO tenants" }
                        TenantId(rs.getString(1))
                    }
                }
                // Omit user_id (PG-generated UUID) and email (no unverified admin email write path).
                val ownerUserId = conn.prepareStatement(
                    """INSERT INTO users (tenant_id, username, display_name, password_hash, password_updated_at, tenant_role, created_at)
                       VALUES (?, ?, ?, ?, ?, 'owner', ?)
                       RETURNING user_id""",
                ).use { stmt ->
                    stmt.setString(1, tenantId.value)
                    stmt.setString(2, canonicalUsername)
                    stmt.setString(3, normalizedDisplay)
                    stmt.setString(4, passwordHash)
                    stmt.setObject(5, nowOffset)
                    stmt.setObject(6, nowOffset)
                    stmt.executeQuery().use { rs ->
                        check(rs.next()) { "Missing user_id from INSERT INTO users" }
                        UserId(rs.getString(1))
                    }
                }
                insertAdminAuditLogTx(
                    tx = this,
                    sourceIp = sourceIp,
                    action = AdminAuditActions.TenantCreate,
                    targetType = AdminAuditTargetType.Tenant.dbValue(),
                    targetId = tenantId.value,
                    outcome = AdminAuditOutcome.Succeeded.dbValue(),
                    rawDetail = mapOf(
                        "mode" to "direct_owner",
                        "tenantId" to tenantId.value,
                        "userId" to ownerUserId.value,
                        "name" to trimmedName,
                    ),
                    now = now,
                )
                AdminTenantSummary(
                    tenantId = tenantId,
                    name = trimmedName,
                    createdAt = now,
                    updatedAt = now,
                    deletingAt = null,
                    activeMemberCount = 1L,
                    deletingMemberCount = 0L,
                    ownerUserId = ownerUserId,
                    ownerUsername = canonicalUsername,
                    ownerDisplayName = normalizedDisplay,
                )
            }
        } catch (failure: PostgresFailure) {
            if (failure.kind == PostgresErrorKind.UniqueViolation) {
                throw AdminOperationException(AdminErrorCode.Conflict, "Login identity is unavailable.")
            }
            throw failure
        }
    }

    public suspend fun createTenantWithOwnerInvite(
        tenantName: String,
        inviteId: String,
        expiresInHours: Int,
        tokenHash: String,
        sourceIp: String,
    ): Pair<AdminTenantSummary, AdminInvitationRecord> {
        val trimmedName = tenantName.trim()
        if (trimmedName.isEmpty() || '\u0000' in tenantName) {
            throw AdminOperationException(AdminErrorCode.InvalidRequest, "Tenant name must not be blank.")
        }
        return try {
            database.suspendTransaction {
                if (!isInvitationsEnabled(lock = true)) {
                    throw AdminOperationException(AdminErrorCode.InvitationsDisabled, "Global invitations are currently disabled.")
                }
                val now = clock.now()
                val nowOffset = now.toOffsetDateTime()
                val conn = connection.connection as Connection
                val tenantId = conn.prepareStatement(
                    """INSERT INTO tenants (name, created_at, updated_at)
                       VALUES (?, ?, ?)
                       RETURNING tenant_id""",
                ).use { stmt ->
                    stmt.setString(1, trimmedName)
                    stmt.setObject(2, nowOffset)
                    stmt.setObject(3, nowOffset)
                    stmt.executeQuery().use { rs ->
                        check(rs.next()) { "Missing tenant_id from INSERT INTO tenants" }
                        TenantId(rs.getString(1))
                    }
                }
                val invite = conn.insertAdminInvitation(
                    tenantId = tenantId,
                    inviteId = inviteId,
                    role = TenantRole.Owner,
                    now = now,
                    expiresInHours = expiresInHours,
                    tokenHash = tokenHash,
                )
                insertAdminAuditLogTx(
                    tx = this,
                    sourceIp = sourceIp,
                    action = AdminAuditActions.TenantCreate,
                    targetType = AdminAuditTargetType.Tenant.dbValue(),
                    targetId = tenantId.value,
                    outcome = AdminAuditOutcome.Succeeded.dbValue(),
                    rawDetail = mapOf(
                        "mode" to "owner_invite",
                        "tenantId" to tenantId.value,
                        "inviteId" to inviteId,
                        "expiresInHours" to expiresInHours.toString(),
                        "name" to trimmedName,
                    ),
                    now = now,
                )
                val summary = AdminTenantSummary(
                    tenantId = tenantId,
                    name = trimmedName,
                    createdAt = now,
                    updatedAt = now,
                    deletingAt = null,
                    activeMemberCount = 0L,
                    deletingMemberCount = 0L,
                    ownerUserId = null,
                    ownerUsername = null,
                    ownerDisplayName = null,
                )
                summary to invite
            }
        } catch (failure: PostgresFailure) {
            if (failure.kind == PostgresErrorKind.UniqueViolation) {
                throw AdminOperationException(AdminErrorCode.Conflict, "Unable to create tenant invitation; please retry.")
            }
            throw failure
        }
    }

    public suspend fun renameTenant(
        tenantId: TenantId,
        name: String,
        sourceIp: String,
    ): AdminTenantSummary = database.suspendTransaction {
        val conn = connection.connection as Connection
        val deletingAt = lockTenantRow(conn, tenantId)
            ?: throw AdminOperationException(AdminErrorCode.NotFound, "Tenant not found.")
        if (!canAcceptTenantMutation(deletingAt.second)) {
            throw AdminOperationException(AdminErrorCode.TenantDeleting, "Tenant is deleting.")
        }
        val now = clock.now()
        val trimmed = name.trim()
        conn.prepareStatement("UPDATE tenants SET name = ?, updated_at = ? WHERE tenant_id = ?").use { stmt ->
            stmt.setString(1, trimmed)
            stmt.setObject(2, now.toOffsetDateTime())
            stmt.setString(3, tenantId.value)
            check(stmt.executeUpdate() == 1)
        }
        insertAdminAuditLogTx(
            tx = this,
            sourceIp = sourceIp,
            action = AdminAuditActions.TenantRename,
            targetType = AdminAuditTargetType.Tenant.dbValue(),
            targetId = tenantId.value,
            outcome = AdminAuditOutcome.Succeeded.dbValue(),
            rawDetail = mapOf("tenantId" to tenantId.value, "name" to trimmed),
            now = now,
        )
        conn.prepareStatement(
            """SELECT t.tenant_id, t.name, t.created_at, t.updated_at, t.deleting_at,
                      count(u.user_id) FILTER (WHERE u.deleting_at IS NULL) AS active_members,
                      count(u.user_id) FILTER (WHERE u.deleting_at IS NOT NULL) AS deleting_members,
                      o.user_id AS owner_user_id,
                      o.username AS owner_username,
                      o.display_name AS owner_display_name
               FROM tenants t
               LEFT JOIN users u ON u.tenant_id = t.tenant_id
               LEFT JOIN users o ON o.tenant_id = t.tenant_id AND o.tenant_role = 'owner' AND o.deleting_at IS NULL
               WHERE t.tenant_id = ?
               GROUP BY t.tenant_id, t.name, t.created_at, t.updated_at, t.deleting_at, o.user_id, o.username, o.display_name""",
        ).use { stmt ->
            stmt.setString(1, tenantId.value)
            stmt.executeQuery().use { rs ->
                check(rs.next())
                rs.readTenantSummary()
            }
        }
    }

    public suspend fun createInvitation(
        tenantId: TenantId,
        role: TenantRole,
        inviteId: String,
        expiresInHours: Int,
        tokenHash: String,
        sourceIp: String,
    ): AdminInvitationRecord = database.suspendTransaction {
        val conn = connection.connection as Connection
        if (!isInvitationsEnabled(lock = true)) {
            throw AdminOperationException(AdminErrorCode.InvitationsDisabled, "Global invitations are currently disabled.")
        }
        val tenantRow = lockTenantRow(conn, tenantId)
            ?: throw AdminOperationException(AdminErrorCode.NotFound, "Tenant not found.")
        val tenantDeleting = tenantRow.second != null
        if (tenantDeleting) {
            throw AdminOperationException(AdminErrorCode.TenantDeleting, "Tenant is deleting.")
        }
        if (role == TenantRole.Owner) {
            val hasActiveOwner = conn.prepareStatement(
                "SELECT 1 FROM users WHERE tenant_id = ? AND tenant_role = 'owner' AND deleting_at IS NULL LIMIT 1",
            ).use { stmt ->
                stmt.setString(1, tenantId.value)
                stmt.executeQuery().use { it.next() }
            }
            if (!canIssueAdminOwnerInvite(tenantDeleting = false, hasActiveOwner = hasActiveOwner)) {
                throw AdminOperationException(AdminErrorCode.Conflict, "Tenant already has an active Owner.")
            }
        }
        val now = clock.now()
        val invite = conn.insertAdminInvitation(
            tenantId = tenantId,
            inviteId = inviteId,
            role = role,
            now = now,
            expiresInHours = expiresInHours,
            tokenHash = tokenHash,
        )
        insertAdminAuditLogTx(
            tx = this,
            sourceIp = sourceIp,
            action = AdminAuditActions.InvitationCreate,
            targetType = AdminAuditTargetType.Invitation.dbValue(),
            targetId = inviteId,
            outcome = AdminAuditOutcome.Succeeded.dbValue(),
            rawDetail = mapOf(
                "tenantId" to tenantId.value,
                "inviteId" to inviteId,
                "role" to role.name.lowercase(),
                "expiresInHours" to expiresInHours.toString(),
            ),
            now = now,
        )
        invite
    }

    public suspend fun revokeInvitation(
        tenantId: TenantId,
        inviteId: String,
        sourceIp: String,
    ): Boolean = database.suspendTransaction {
        val conn = connection.connection as Connection
        val deleted = conn.prepareStatement(
            "DELETE FROM tenant_invitations WHERE tenant_id = ? AND invite_id = ? AND accepted_at IS NULL",
        ).use { stmt ->
            stmt.setString(1, tenantId.value)
            stmt.setString(2, inviteId)
            stmt.executeUpdate() == 1
        }
        if (deleted) {
            insertAdminAuditLogTx(
                tx = this,
                sourceIp = sourceIp,
                action = AdminAuditActions.InvitationRevoke,
                targetType = AdminAuditTargetType.Invitation.dbValue(),
                targetId = inviteId,
                outcome = AdminAuditOutcome.Succeeded.dbValue(),
                rawDetail = mapOf("tenantId" to tenantId.value, "inviteId" to inviteId),
                now = clock.now(),
            )
        }
        deleted
    }

    /**
     * Atomically fences a tenant and all its members/credentials/environments for two-phase deletion.
     * Strict lock order: `tenants FOR UPDATE` -> `users ORDER BY user_id FOR UPDATE` -> `tenant_invitations`
     * -> `email_challenges` -> `cloud_environments` -> `cloud_device_tokens` -> `cloud_browser_sessions`.
     */
    public suspend fun beginTenantDeletion(
        tenantId: TenantId,
        sourceIp: String,
    ): AdminTenantDeletionBeginResult = database.suspendTransaction {
        val conn = connection.connection as Connection
        val tenantRow = lockTenantRow(conn, tenantId)
            ?: throw AdminOperationException(AdminErrorCode.NotFound, "Tenant not found.")
        val now = clock.now()
        val nowOffset = now.toOffsetDateTime()
        val alreadyDeleting = tenantRow.second != null
        val deletingAt = tenantRow.second ?: run {
            conn.prepareStatement(
                "UPDATE tenants SET deleting_at = ?, updated_at = ? WHERE tenant_id = ? RETURNING deleting_at",
            ).use { stmt ->
                stmt.setObject(1, nowOffset)
                stmt.setObject(2, nowOffset)
                stmt.setString(3, tenantId.value)
                stmt.executeQuery().use { rs ->
                    check(rs.next())
                    rs.getInstant("deleting_at")
                }
            }
        }
        val userIds = conn.prepareStatement(
            "SELECT user_id, deleting_at FROM users WHERE tenant_id = ? ORDER BY user_id FOR UPDATE",
        ).use { stmt ->
            stmt.setString(1, tenantId.value)
            stmt.executeQuery().use { rs ->
                buildList { while (rs.next()) add(UserId(rs.getString(1))) }
            }
        }
        val fencedUsers = conn.prepareStatement(
            "UPDATE users SET deleting_at = ? WHERE tenant_id = ? AND deleting_at IS NULL",
        ).use { stmt ->
            stmt.setObject(1, deletingAt.toOffsetDateTime())
            stmt.setString(2, tenantId.value)
            stmt.executeUpdate().toLong()
        }
        val deletedInvites = conn.prepareStatement(
            "DELETE FROM tenant_invitations WHERE tenant_id = ? AND accepted_at IS NULL",
        ).use { stmt ->
            stmt.setString(1, tenantId.value)
            stmt.executeUpdate().toLong()
        }
        deleteEmailChallengesForUsers(userIds)
        val revokedEnvs = conn.prepareStatement(
            """UPDATE cloud_environments SET revoked_at = ?
               WHERE tenant_id = ? AND revoked_at IS NULL
               RETURNING environment_id""",
        ).use { stmt ->
            stmt.setObject(1, nowOffset)
            stmt.setString(2, tenantId.value)
            stmt.executeQuery().use { rs ->
                buildList { while (rs.next()) add(EnvironmentId(rs.getString(1))) }
            }
        }
        val allEnvIds = conn.prepareStatement(
            "SELECT environment_id FROM cloud_environments WHERE tenant_id = ? ORDER BY environment_id",
        ).use { stmt ->
            stmt.setString(1, tenantId.value)
            stmt.executeQuery().use { rs ->
                buildList { while (rs.next()) add(rs.getString(1)) }
            }
        }
        val userIdArray = userIds.map { it.value }.toTypedArray()
        val envIdArray = allEnvIds.toTypedArray()
        val revokedTokenIds = if (userIdArray.isEmpty() && envIdArray.isEmpty()) {
            emptyList()
        } else {
            conn.prepareStatement(
                """UPDATE cloud_device_tokens SET revoked_at = ?
                   WHERE revoked_at IS NULL AND (user_id = ANY(?) OR bound_environment_id = ANY(?))
                   RETURNING token_id""",
            ).use { stmt ->
                stmt.setObject(1, nowOffset)
                stmt.setArray(2, conn.createArrayOf("text", userIdArray))
                stmt.setArray(3, conn.createArrayOf("text", envIdArray))
                stmt.executeQuery().use { rs ->
                    buildList { while (rs.next()) add(rs.getString(1)) }
                }
            }
        }
        val revokedSessions = if (userIdArray.isEmpty() && revokedTokenIds.isEmpty()) {
            0L
        } else {
            conn.prepareStatement(
                """UPDATE cloud_browser_sessions SET revoked_at = ?
                   WHERE revoked_at IS NULL AND (user_id = ANY(?) OR token_id = ANY(?))""",
            ).use { stmt ->
                stmt.setObject(1, nowOffset)
                stmt.setArray(2, conn.createArrayOf("text", userIdArray))
                stmt.setArray(3, conn.createArrayOf("text", revokedTokenIds.toTypedArray()))
                stmt.executeUpdate().toLong()
            }
        }
        insertAdminAuditLogTx(
            tx = this,
            sourceIp = sourceIp,
            action = AdminAuditActions.TenantDeleteBegin,
            targetType = AdminAuditTargetType.Tenant.dbValue(),
            targetId = tenantId.value,
            outcome = AdminAuditOutcome.Accepted.dbValue(),
            rawDetail = mapOf(
                "tenantId" to tenantId.value,
                "alreadyDeleting" to alreadyDeleting.toString(),
                "fencedUsers" to fencedUsers.toString(),
                "deletedInvitations" to deletedInvites.toString(),
                "revokedEnvironments" to revokedEnvs.size.toString(),
                "revokedTokens" to revokedTokenIds.size.toString(),
                "revokedSessions" to revokedSessions.toString(),
            ),
            now = now,
        )
        AdminTenantDeletionBeginResult(
            response = AdminAcceptedResponse(
                accepted = true,
                alreadyDeleting = alreadyDeleting,
                targetId = tenantId.value,
                deletingAt = deletingAt,
            ),
            affectedUserIds = userIds.toSet(),
            revokedEnvironmentIds = revokedEnvs,
            revokedTokenIds = revokedTokenIds,
            revokedSessionCount = revokedSessions,
            deletedInvitationCount = deletedInvites,
        )
    }

    /**
     * Scans and finalizes only fenced tenants (`tenants.deleting_at IS NOT NULL`) with zero remaining users.
     * Active zero-member tenants are never deleted.
     */
    public suspend fun finishPendingTenantDeletions(
        shouldStop: () -> Boolean = { false },
    ): List<AdminTenantDeletionFinishResult> {
        if (shouldStop()) return emptyList()
        val candidates = database.suspendTransaction {
            val conn = connection.connection as Connection
            conn.createStatement().use { stmt ->
                stmt.executeQuery(
                    """SELECT t.tenant_id, t.deleting_at FROM tenants t
                       WHERE t.deleting_at IS NOT NULL
                         AND NOT EXISTS (SELECT 1 FROM users u WHERE u.tenant_id = t.tenant_id)
                       ORDER BY t.deleting_at ASC, t.tenant_id ASC
                       LIMIT 100""",
                ).use { rs ->
                    buildList { while (rs.next()) add(TenantId(rs.getString(1)) to rs.getInstant("deleting_at")) }
                }
            }
        }
        val finished = mutableListOf<AdminTenantDeletionFinishResult>()
        for ((tenantId, deletingAt) in candidates) {
            if (shouldStop()) break
            try {
                finishTenantDeletion(tenantId, deletingAt)?.let(finished::add)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (handoff: StorageHandoff) {
                throw handoff
            } catch (failure: Exception) {
                adminStoreLogger.warn(credentialFailure("Finalizing tenant deletion", failure)) {
                    "Tenant ${tenantId.value} remains fenced for retry."
                }
            }
        }
        return finished
    }

    private suspend fun finishTenantDeletion(
        tenantId: TenantId,
        expectedDeletingAt: Instant,
    ): AdminTenantDeletionFinishResult? = database.suspendTransaction(
        isolation = PostgresTransactionIsolation.ReadCommitted,
    ) {
        withProjectionChanges {
            val conn = connection.connection as Connection
            val locked = lockTenantRow(conn, tenantId) ?: return@withProjectionChanges null
            val remainingUsers = conn.prepareStatement("SELECT count(*) FROM users WHERE tenant_id = ?").use { stmt ->
                stmt.setString(1, tenantId.value)
                stmt.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
            }
            if (locked.second != expectedDeletingAt ||
                evaluateTenantDeletionStep(locked.second, remainingUsers) != TenantDeletionStep.FinalizeTenant
            ) {
                return@withProjectionChanges null
            }
            val (hadProviders, hadMcp, hadAcp, hadEnvs) = conn.prepareStatement(
                """SELECT
                       EXISTS (SELECT 1 FROM cloud_providers WHERE tenant_id = ?),
                       EXISTS (SELECT 1 FROM cloud_mcp_servers WHERE tenant_id = ?),
                       EXISTS (SELECT 1 FROM acp_client_configs WHERE tenant_id = ?),
                       EXISTS (SELECT 1 FROM cloud_environments WHERE tenant_id = ?)""",
            ).use { stmt ->
                repeat(4) { stmt.setString(it + 1, tenantId.value) }
                stmt.executeQuery().use { rs ->
                    check(rs.next())
                    listOf(rs.getBoolean(1), rs.getBoolean(2), rs.getBoolean(3), rs.getBoolean(4))
                }
            }
            if (!deleteFencedTenantAndMarkProjectionDeleted(tenantId, expectedDeletingAt)) {
                return@withProjectionChanges null
            }
            if (hadProviders) hintAfterCommit(ConfigHint.Providers)
            if (hadAcp) hintAfterCommit(ConfigHint.Acp)
            insertAdminAuditLogTx(
                tx = this,
                sourceIp = "worker",
                action = AdminAuditActions.TenantDeleteFinish,
                targetType = AdminAuditTargetType.Tenant.dbValue(),
                targetId = tenantId.value,
                outcome = AdminAuditOutcome.Succeeded.dbValue(),
                rawDetail = mapOf("tenantId" to tenantId.value),
                now = clock.now(),
            )
            AdminTenantDeletionFinishResult(tenantId, hadProviders, hadMcp, hadAcp, hadEnvs)
        }
    }

    public suspend fun listUsers(
        tenantId: TenantId?,
        role: TenantRole?,
        status: AdminUserStatus?,
        query: String?,
        limit: Int,
        offset: Int,
    ): AdminPage<AdminUserSummary> = readOnlySnapshot {
        val conn = connection.connection as Connection
        val clauses = mutableListOf<String>()
        val params = mutableListOf<Any>()
        if (tenantId != null) {
            clauses += "u.tenant_id = ?"
            params += tenantId.value
        }
        if (role != null) {
            clauses += "u.tenant_role = ?"
            params += role.name.lowercase()
        }
        when (status) {
            AdminUserStatus.Active -> clauses += "u.deleting_at IS NULL"
            AdminUserStatus.Deleting -> clauses += "u.deleting_at IS NOT NULL"
            null -> Unit
        }
        query?.trim()?.takeIf { it.isNotEmpty() }?.let { q ->
            val like = "%${escapeLike(q)}%"
            clauses += "(u.user_id ILIKE ? ESCAPE '\\' OR u.username ILIKE ? ESCAPE '\\' OR u.display_name ILIKE ? ESCAPE '\\' OR t.name ILIKE ? ESCAPE '\\')"
            repeat(4) { params += like }
        }
        val whereSql = if (clauses.isEmpty()) "" else "WHERE " + clauses.joinToString(" AND ")
        val total = conn.prepareStatement(
            "SELECT count(*) FROM users u JOIN tenants t ON t.tenant_id = u.tenant_id $whereSql",
        ).use { stmt ->
            params.forEachIndexed { idx, value -> stmt.setObject(idx + 1, value) }
            stmt.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
        }
        val items = conn.prepareStatement(
            """SELECT u.user_id, u.tenant_id, t.name AS tenant_name, u.username, u.display_name, u.tenant_role,
                      u.deleting_at, u.created_at, u.password_updated_at
               FROM users u JOIN tenants t ON t.tenant_id = u.tenant_id
               $whereSql
               ORDER BY u.created_at DESC, u.username ASC
               LIMIT ? OFFSET ?""",
        ).use { stmt ->
            params.forEachIndexed { idx, value -> stmt.setObject(idx + 1, value) }
            stmt.setInt(params.size + 1, limit)
            stmt.setInt(params.size + 2, offset)
            stmt.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.readUserSummary()) } }
        }
        AdminPage(items, total, limit, offset)
    }

    public suspend fun getUserDetail(userId: UserId): AdminUserDetail? = readOnlySnapshot {
        val conn = connection.connection as Connection
        val row = conn.prepareStatement(
            """SELECT u.user_id, u.tenant_id, t.name AS tenant_name, t.deleting_at AS tenant_deleting_at,
                      u.username, u.display_name, u.tenant_role, u.deleting_at, u.created_at, u.password_updated_at
               FROM users u JOIN tenants t ON t.tenant_id = u.tenant_id
               WHERE u.user_id = ?""",
        ).use { stmt ->
            stmt.setString(1, userId.value)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) null
                else rs.readUserSummary() to rs.getInstantOrNull("tenant_deleting_at")
            }
        } ?: return@readOnlySnapshot null
        val counts = conn.prepareStatement(
            """SELECT
                   (SELECT count(*) FROM cloud_browser_sessions WHERE user_id = ? AND revoked_at IS NULL AND expires_at > now()),
                   (SELECT count(*) FROM cloud_device_tokens WHERE user_id = ? AND revoked_at IS NULL AND (expires_at IS NULL OR expires_at > now())),
                   (SELECT count(*) FROM cloud_environments WHERE user_id = ? AND revoked_at IS NULL)""",
        ).use { stmt ->
            repeat(3) { stmt.setString(it + 1, userId.value) }
            stmt.executeQuery().use { rs ->
                check(rs.next())
                Triple(rs.getLong(1), rs.getLong(2), rs.getLong(3))
            }
        }
        AdminUserDetail(row.first, counts.first, counts.second, counts.third, row.second)
    }

    public suspend fun resetUserPassword(
        userId: UserId,
        passwordHash: String,
        sourceIp: String,
    ): Long = database.suspendTransaction {
        val conn = connection.connection as Connection
        val row = conn.prepareStatement(
            "SELECT tenant_id, deleting_at FROM users WHERE user_id = ? FOR UPDATE",
        ).use { stmt ->
            stmt.setString(1, userId.value)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) null else rs.getString(1) to rs.getInstantOrNull("deleting_at")
            }
        } ?: throw AdminOperationException(AdminErrorCode.NotFound, "User not found.")
        if (row.second != null) {
            throw AdminOperationException(AdminErrorCode.UserDeleting, "User is deleting.")
        }
        val now = clock.now()
        conn.prepareStatement(
            "UPDATE users SET password_hash = ?, password_updated_at = ? WHERE user_id = ?",
        ).use { stmt ->
            stmt.setString(1, passwordHash)
            stmt.setObject(2, now.toOffsetDateTime())
            stmt.setString(3, userId.value)
            check(stmt.executeUpdate() == 1)
        }
        val revokedSessions = conn.prepareStatement(
            "DELETE FROM cloud_browser_sessions WHERE user_id = ?",
        ).use { stmt ->
            stmt.setString(1, userId.value)
            stmt.executeUpdate().toLong()
        }
        deleteEmailChallengesForUser(userId)
        insertAdminAuditLogTx(
            tx = this,
            sourceIp = sourceIp,
            action = AdminAuditActions.UserResetPassword,
            targetType = AdminAuditTargetType.User.dbValue(),
            targetId = userId.value,
            outcome = AdminAuditOutcome.Succeeded.dbValue(),
            rawDetail = mapOf(
                "tenantId" to row.first,
                "userId" to userId.value,
                "revokedSessions" to revokedSessions.toString(),
            ),
            now = now,
        )
        revokedSessions
    }

    public suspend fun logoutAllUserSessions(
        userId: UserId,
        sourceIp: String,
    ): Long = database.suspendTransaction {
        val conn = connection.connection as Connection
        val tenantId = conn.prepareStatement("SELECT tenant_id FROM users WHERE user_id = ? FOR SHARE").use { stmt ->
            stmt.setString(1, userId.value)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        } ?: throw AdminOperationException(AdminErrorCode.NotFound, "User not found.")
        val revoked = conn.prepareStatement("DELETE FROM cloud_browser_sessions WHERE user_id = ?").use { stmt ->
            stmt.setString(1, userId.value)
            stmt.executeUpdate().toLong()
        }
        insertAdminAuditLogTx(
            tx = this,
            sourceIp = sourceIp,
            action = AdminAuditActions.UserLogoutAll,
            targetType = AdminAuditTargetType.User.dbValue(),
            targetId = userId.value,
            outcome = AdminAuditOutcome.Succeeded.dbValue(),
            rawDetail = mapOf(
                "tenantId" to tenantId,
                "userId" to userId.value,
                "revokedSessions" to revoked.toString(),
            ),
            now = clock.now(),
        )
        revoked
    }

    public suspend fun changeUserRole(
        userId: UserId,
        nextRole: TenantRole,
        replaceExistingOwner: Boolean,
        confirmWithoutOwner: Boolean,
        sourceIp: String,
    ): AdminUserRoleChangeResult = database.suspendTransaction {
        val conn = connection.connection as Connection
        val tenantId = conn.prepareStatement("SELECT tenant_id FROM users WHERE user_id = ?").use { stmt ->
            stmt.setString(1, userId.value)
            stmt.executeQuery().use { rs -> if (rs.next()) TenantId(rs.getString(1)) else null }
        } ?: throw AdminOperationException(AdminErrorCode.NotFound, "User not found.")
        val tenantRow = lockTenantRow(conn, tenantId)
            ?: throw AdminOperationException(AdminErrorCode.NotFound, "Tenant not found.")
        if (!canAcceptTenantMutation(tenantRow.second)) {
            throw AdminOperationException(AdminErrorCode.TenantDeleting, "Tenant is deleting.")
        }
        val lockedUsers = lockTenantUsers(conn, tenantId, targetUserId = userId, withOwnerLabel = true)
        val activeOwner = lockedUsers.activeOwner
        val decision = evaluateAdminRoleChange(
            targetUserId = userId,
            targetRole = lockedUsers.targetRole,
            targetDeleting = lockedUsers.targetDeletingAt != null,
            activeOwnerId = activeOwner?.id,
            nextRole = nextRole,
            replaceExistingOwner = replaceExistingOwner,
            confirmWithoutOwner = confirmWithoutOwner,
        )
        val demoteOwnerId = when (decision) {
            is AdminRoleDecision.Allowed -> decision.demoteOwnerId
            AdminRoleDecision.TargetDeleting ->
                throw AdminOperationException(AdminErrorCode.UserDeleting, "User is deleting.")
            is AdminRoleDecision.RequiresOwnerReplacementConfirmation -> {
                val ownerLabel = activeOwner?.takeIf { it.id == decision.existingOwnerId }?.label ?: "current Owner"
                throw AdminOperationException(
                    AdminErrorCode.OwnerConfirmationRequired,
                    "Confirm replacing the existing active Owner ($ownerLabel).",
                )
            }
            AdminRoleDecision.RequiresNoOwnerConfirmation ->
                throw AdminOperationException(
                    AdminErrorCode.OwnerConfirmationRequired,
                    "Confirm demoting the sole active Owner (tenant will temporarily have no Owner).",
                )
        }
        // Demote outgoing owner first so users_single_active_owner_idx holds at every instant.
        if (demoteOwnerId != null) {
            conn.prepareStatement(
                "UPDATE users SET tenant_role = 'admin' WHERE user_id = ? AND tenant_id = ? AND tenant_role = 'owner' AND deleting_at IS NULL",
            ).use { stmt ->
                stmt.setString(1, demoteOwnerId.value)
                stmt.setString(2, tenantId.value)
                check(stmt.executeUpdate() == 1)
            }
        }
        val summaryColumns = "u.user_id, u.tenant_id, t.name AS tenant_name, u.username, u.display_name, " +
            "u.tenant_role, u.deleting_at, u.created_at, u.password_updated_at"
        fun java.sql.PreparedStatement.querySingleUserSummary(): AdminUserSummary = executeQuery().use { rs ->
            check(rs.next())
            val summary = rs.readUserSummary()
            check(!rs.next())
            summary
        }

        val updated = if (lockedUsers.targetRole != nextRole) {
            conn.prepareStatement(
                """UPDATE users AS u SET tenant_role = ?
                   FROM tenants AS t
                   WHERE u.user_id = ? AND u.tenant_id = ? AND u.deleting_at IS NULL
                     AND t.tenant_id = u.tenant_id
                   RETURNING $summaryColumns""",
            ).use { stmt ->
                stmt.setString(1, nextRole.name.lowercase())
                stmt.setString(2, userId.value)
                stmt.setString(3, tenantId.value)
                stmt.querySingleUserSummary()
            }
        } else {
            conn.prepareStatement(
                """SELECT $summaryColumns
                   FROM users u JOIN tenants t ON t.tenant_id = u.tenant_id
                   WHERE u.user_id = ?""",
            ).use { stmt ->
                stmt.setString(1, userId.value)
                stmt.querySingleUserSummary()
            }
        }
        insertAdminAuditLogTx(
            tx = this,
            sourceIp = sourceIp,
            action = AdminAuditActions.UserRoleChange,
            targetType = AdminAuditTargetType.User.dbValue(),
            targetId = userId.value,
            outcome = AdminAuditOutcome.Succeeded.dbValue(),
            rawDetail = buildMap {
                put("tenantId", tenantId.value)
                put("userId", userId.value)
                put("previousRole", lockedUsers.targetRole.name.lowercase())
                put("nextRole", nextRole.name.lowercase())
                put("replaceExistingOwner", replaceExistingOwner.toString())
                put("confirmWithoutOwner", confirmWithoutOwner.toString())
                demoteOwnerId?.let { put("demotedOwnerId", it.value) }
            },
            now = clock.now(),
        )
        AdminUserRoleChangeResult(updated, demoteOwnerId)
    }

    public suspend fun beginUserDeletion(
        userId: UserId,
        confirmWithoutOwner: Boolean,
        sourceIp: String,
    ): AdminUserDeletionBeginResult = database.suspendTransaction {
        val conn = connection.connection as Connection
        val tenantId = conn.prepareStatement("SELECT tenant_id FROM users WHERE user_id = ?").use { stmt ->
            stmt.setString(1, userId.value)
            stmt.executeQuery().use { rs -> if (rs.next()) TenantId(rs.getString(1)) else null }
        } ?: throw AdminOperationException(AdminErrorCode.NotFound, "User not found.")
        lockTenantRow(conn, tenantId)
            ?: throw AdminOperationException(AdminErrorCode.NotFound, "Tenant not found.")
        val lockedUsers = lockTenantUsers(conn, tenantId, targetUserId = userId, withOwnerLabel = false)
        val targetDeletingAt = lockedUsers.targetDeletingAt
        val alreadyDeleting = targetDeletingAt != null
        val deletingAt = markLockedUserDeleting(userId, targetDeletingAt) {
            when (
                evaluateAdminUserDeletion(
                    targetUserId = userId,
                    targetRole = lockedUsers.targetRole,
                    targetDeleting = false,
                    activeOwnerId = lockedUsers.activeOwner?.id,
                    confirmWithoutOwner = confirmWithoutOwner,
                )
            ) {
                is AdminRoleDecision.Allowed -> Unit
                AdminRoleDecision.RequiresNoOwnerConfirmation ->
                    throw AdminOperationException(
                        AdminErrorCode.OwnerConfirmationRequired,
                        "Confirm deleting the sole active Owner (tenant will temporarily have no Owner).",
                    )
                else -> throw AdminOperationException(AdminErrorCode.UserDeleting, "User is deleting.")
            }
            clock.now()
        }
        insertAdminAuditLogTx(
            tx = this,
            sourceIp = sourceIp,
            action = AdminAuditActions.UserDeleteBegin,
            targetType = AdminAuditTargetType.User.dbValue(),
            targetId = userId.value,
            outcome = AdminAuditOutcome.Accepted.dbValue(),
            rawDetail = mapOf(
                "tenantId" to tenantId.value,
                "userId" to userId.value,
                "alreadyDeleting" to alreadyDeleting.toString(),
                "confirmWithoutOwner" to confirmWithoutOwner.toString(),
            ),
            now = clock.now(),
        )
        hintAfterCommit(MemberRemovalsPending)
        AdminUserDeletionBeginResult(
            response = AdminAcceptedResponse(true, alreadyDeleting, userId.value, deletingAt),
            fence = RemovalFence(ResourceOwner.User(userId, tenantId), deletingAt),
        )
    }

    public suspend fun listEnvironments(
        tenantId: TenantId?,
        userId: UserId?,
        includeRevoked: Boolean,
        limit: Int,
        offset: Int,
    ): AdminPage<AdminEnvironmentRecord> = readOnlySnapshot {
        val conn = connection.connection as Connection
        val clauses = mutableListOf<String>()
        val params = mutableListOf<Any>()
        if (tenantId != null) {
            clauses += "tenant_id = ?"
            params += tenantId.value
        }
        if (userId != null) {
            clauses += "user_id = ?"
            params += userId.value
        }
        if (!includeRevoked) clauses += "revoked_at IS NULL"
        val whereSql = if (clauses.isEmpty()) "" else "WHERE " + clauses.joinToString(" AND ")
        val total = conn.prepareStatement("SELECT count(*) FROM cloud_environments $whereSql").use { stmt ->
            params.forEachIndexed { idx, value -> stmt.setObject(idx + 1, value) }
            stmt.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
        }
        val items = conn.prepareStatement(
            """SELECT environment_id, tenant_id, user_id, owner_kind, display_name, custom_display_name,
                      os_platform, hostname, next_connection_generation, last_heartbeat_at, revoked_at, created_at
               FROM cloud_environments $whereSql
               ORDER BY created_at DESC, environment_id ASC
               LIMIT ? OFFSET ?""",
        ).use { stmt ->
            params.forEachIndexed { idx, value -> stmt.setObject(idx + 1, value) }
            stmt.setInt(params.size + 1, limit)
            stmt.setInt(params.size + 2, offset)
            stmt.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        val platformRaw = rs.getString("os_platform").trim()
                        val platform = OsPlatform.entries.firstOrNull { it.name.equals(platformRaw, ignoreCase = true) }
                            ?: error("Unknown os_platform: '$platformRaw'")
                        val display = rs.getString("custom_display_name")?.trim()?.takeIf { it.isNotEmpty() }
                            ?: rs.getString("display_name")
                        add(
                            AdminEnvironmentRecord(
                                environmentId = EnvironmentId(rs.getString("environment_id")),
                                tenantId = TenantId(rs.getString("tenant_id")),
                                ownerUserId = rs.getString("user_id")?.let(::UserId),
                                ownerKind = rs.getString("owner_kind"),
                                displayName = display,
                                osPlatform = platform,
                                hostname = rs.getString("hostname"),
                                nextConnectionGeneration = rs.getLong("next_connection_generation"),
                                lastHeartbeatAt = rs.getInstantOrNull("last_heartbeat_at"),
                                revokedAt = rs.getInstantOrNull("revoked_at"),
                                createdAt = rs.getInstant("created_at"),
                                online = false,
                                ownerInstanceId = null,
                            ),
                        )
                    }
                }
            }
        }
        AdminPage(items, total, limit, offset)
    }

    public suspend fun revokeEnvironmentAdmin(
        environmentId: EnvironmentId,
        sourceIp: String,
    ): AdminEnvironmentRevokeResult = database.suspendTransaction {
        val conn = connection.connection as Connection
        val row = conn.prepareStatement(
            "SELECT user_id, tenant_id, revoked_at FROM cloud_environments WHERE environment_id = ? FOR UPDATE",
        ).use { stmt ->
            stmt.setString(1, environmentId.value)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) null
                else Triple(rs.getString(1)?.let(::UserId), rs.getString(2), rs.getInstantOrNull("revoked_at"))
            }
        } ?: throw AdminOperationException(AdminErrorCode.NotFound, "Environment not found.")
        val now = clock.now()
        val updatedEnv = if (row.third == null) {
            conn.prepareStatement(
                "UPDATE cloud_environments SET revoked_at = ? WHERE environment_id = ? AND revoked_at IS NULL",
            ).use { stmt ->
                stmt.setObject(1, now.toOffsetDateTime())
                stmt.setString(2, environmentId.value)
                stmt.executeUpdate() > 0
            }
        } else false
        val revokedTokens = tokens.revokeBoundTokens(this, environmentId, now)
        val changed = updatedEnv || revokedTokens.isNotEmpty()
        if (changed) {
            insertAdminAuditLogTx(
                tx = this,
                sourceIp = sourceIp,
                action = AdminAuditActions.EnvironmentRevoke,
                targetType = AdminAuditTargetType.Environment.dbValue(),
                targetId = environmentId.value,
                outcome = AdminAuditOutcome.Succeeded.dbValue(),
                rawDetail = mapOf(
                    "tenantId" to row.second,
                    "environmentId" to environmentId.value,
                    "revokedTokens" to revokedTokens.size.toString(),
                ),
                now = now,
            )
        }
        AdminEnvironmentRevokeResult(changed, environmentId, row.first, revokedTokens)
    }

    public suspend fun listDeviceTokens(
        tenantId: TenantId?,
        userId: UserId?,
        environmentId: EnvironmentId?,
        role: TokenRole?,
        includeRevoked: Boolean,
        limit: Int,
        offset: Int,
    ): AdminPage<AdminDeviceTokenRecord> = readOnlySnapshot {
        val conn = connection.connection as Connection
        val clauses = mutableListOf<String>()
        val params = mutableListOf<Any>()
        if (tenantId != null) {
            clauses += "COALESCE(u.tenant_id, e.tenant_id) = ?"
            params += tenantId.value
        }
        if (userId != null) {
            clauses += "t.user_id = ?"
            params += userId.value
        }
        if (environmentId != null) {
            clauses += "t.bound_environment_id = ?"
            params += environmentId.value
        }
        if (role != null) {
            clauses += "t.role = ?"
            params += role.name
        }
        if (!includeRevoked) clauses += "t.revoked_at IS NULL"
        val whereSql = if (clauses.isEmpty()) "" else "WHERE " + clauses.joinToString(" AND ")
        val fromSql = """FROM cloud_device_tokens t
            LEFT JOIN users u ON u.user_id = t.user_id
            LEFT JOIN cloud_environments e ON e.environment_id = t.bound_environment_id"""
        val total = conn.prepareStatement("SELECT count(*) $fromSql $whereSql").use { stmt ->
            params.forEachIndexed { idx, value -> stmt.setObject(idx + 1, value) }
            stmt.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
        }
        val items = conn.prepareStatement(
            """SELECT t.token_id, t.label, t.role, t.user_id,
                      COALESCE(u.tenant_id, e.tenant_id) AS tenant_id,
                      t.bound_environment_id, t.created_at, t.expires_at, t.revoked_at, t.last_used_at
               $fromSql $whereSql
               ORDER BY t.created_at DESC, t.token_id ASC
               LIMIT ? OFFSET ?""",
        ).use { stmt ->
            params.forEachIndexed { idx, value -> stmt.setObject(idx + 1, value) }
            stmt.setInt(params.size + 1, limit)
            stmt.setInt(params.size + 2, offset)
            stmt.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        val roleRaw = rs.getString("role").trim()
                        val tokenRole = TokenRole.entries.firstOrNull { it.name.equals(roleRaw, ignoreCase = true) }
                            ?: error("Unknown token role: '$roleRaw'")
                        add(
                            AdminDeviceTokenRecord(
                                tokenId = rs.getString("token_id"),
                                label = rs.getString("label"),
                                role = tokenRole,
                                userId = rs.getString("user_id")?.let(::UserId),
                                tenantId = rs.getString("tenant_id")?.let(::TenantId),
                                boundEnvironmentId = rs.getString("bound_environment_id")?.let(::EnvironmentId),
                                createdAt = rs.getInstant("created_at"),
                                expiresAt = rs.getInstantOrNull("expires_at"),
                                revokedAt = rs.getInstantOrNull("revoked_at"),
                                lastUsedAt = rs.getInstantOrNull("last_used_at"),
                            ),
                        )
                    }
                }
            }
        }
        AdminPage(items, total, limit, offset)
    }

    public suspend fun revokeDeviceTokenAdmin(
        tokenId: String,
        sourceIp: String,
    ): AdminDeviceTokenRevokeResult = database.suspendTransaction {
        val conn = connection.connection as Connection
        val row = conn.prepareStatement(
            "SELECT user_id, bound_environment_id, revoked_at FROM cloud_device_tokens WHERE token_id = ? FOR UPDATE",
        ).use { stmt ->
            stmt.setString(1, tokenId)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) null
                else Triple(
                    rs.getString(1)?.let(::UserId),
                    rs.getString(2)?.let(::EnvironmentId),
                    rs.getInstantOrNull("revoked_at"),
                )
            }
        } ?: throw AdminOperationException(AdminErrorCode.NotFound, "Device token not found.")
        val now = clock.now()
        val nowOffset = now.toOffsetDateTime()
        val updated = if (row.third == null) {
            conn.prepareStatement(
                "UPDATE cloud_device_tokens SET revoked_at = ? WHERE token_id = ? AND revoked_at IS NULL",
            ).use { stmt ->
                stmt.setObject(1, nowOffset)
                stmt.setString(2, tokenId)
                stmt.executeUpdate() > 0
            }
        } else false
        val revokedSessions = conn.prepareStatement(
            "UPDATE cloud_browser_sessions SET revoked_at = ? WHERE token_id = ? AND revoked_at IS NULL",
        ).use { stmt ->
            stmt.setObject(1, nowOffset)
            stmt.setString(2, tokenId)
            stmt.executeUpdate().toLong()
        }
        val changed = updated || revokedSessions > 0L
        if (changed) {
            insertAdminAuditLogTx(
                tx = this,
                sourceIp = sourceIp,
                action = AdminAuditActions.DeviceTokenRevoke,
                targetType = AdminAuditTargetType.DeviceToken.dbValue(),
                targetId = tokenId,
                outcome = AdminAuditOutcome.Succeeded.dbValue(),
                rawDetail = buildMap {
                    put("tokenId", tokenId)
                    put("revokedSessions", revokedSessions.toString())
                    row.first?.let { put("userId", it.value) }
                    row.second?.let { put("environmentId", it.value) }
                },
                now = now,
            )
        }
        AdminDeviceTokenRevokeResult(changed, tokenId, row.first, row.second, revokedSessions)
    }

    public suspend fun listBrowserSessions(
        tenantId: TenantId?,
        userId: UserId?,
        includeRevoked: Boolean,
        limit: Int,
        offset: Int,
    ): AdminPage<AdminBrowserSessionRecord> = readOnlySnapshot {
        val conn = connection.connection as Connection
        val clauses = mutableListOf<String>()
        val params = mutableListOf<Any>()
        if (tenantId != null) {
            clauses += "u.tenant_id = ?"
            params += tenantId.value
        }
        if (userId != null) {
            clauses += "s.user_id = ?"
            params += userId.value
        }
        if (!includeRevoked) {
            clauses += "s.revoked_at IS NULL AND s.expires_at > now()"
        }
        val whereSql = if (clauses.isEmpty()) "" else "WHERE " + clauses.joinToString(" AND ")
        val fromSql = "FROM cloud_browser_sessions s JOIN users u ON u.user_id = s.user_id"
        val total = conn.prepareStatement("SELECT count(*) $fromSql $whereSql").use { stmt ->
            params.forEachIndexed { idx, value -> stmt.setObject(idx + 1, value) }
            stmt.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
        }
        val items = conn.prepareStatement(
            """SELECT s.session_id_hash, s.user_id, u.tenant_id, s.token_id, s.auth_method,
                      s.created_at, s.expires_at, s.revoked_at, s.last_seen_at
               $fromSql $whereSql
               ORDER BY s.created_at DESC, s.session_id_hash ASC
               LIMIT ? OFFSET ?""",
        ).use { stmt ->
            params.forEachIndexed { idx, value -> stmt.setObject(idx + 1, value) }
            stmt.setInt(params.size + 1, limit)
            stmt.setInt(params.size + 2, offset)
            stmt.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        add(
                            AdminBrowserSessionRecord(
                                sessionIdHash = rs.getString("session_id_hash"),
                                userId = UserId(rs.getString("user_id")),
                                tenantId = TenantId(rs.getString("tenant_id")),
                                tokenId = rs.getString("token_id"),
                                authMethod = rs.getString("auth_method"),
                                createdAt = rs.getInstant("created_at"),
                                expiresAt = rs.getInstant("expires_at"),
                                revokedAt = rs.getInstantOrNull("revoked_at"),
                                lastSeenAt = rs.getInstantOrNull("last_seen_at"),
                            ),
                        )
                    }
                }
            }
        }
        AdminPage(items, total, limit, offset)
    }

    public suspend fun revokeBrowserSessionAdmin(
        sessionIdHash: String,
        sourceIp: String,
    ): AdminBrowserSessionRevokeResult = database.suspendTransaction {
        val conn = connection.connection as Connection
        val row = conn.prepareStatement(
            "SELECT user_id, revoked_at FROM cloud_browser_sessions WHERE session_id_hash = ? FOR UPDATE",
        ).use { stmt ->
            stmt.setString(1, sessionIdHash)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) null else UserId(rs.getString(1)) to rs.getInstantOrNull("revoked_at")
            }
        } ?: throw AdminOperationException(AdminErrorCode.NotFound, "Browser session not found.")
        val now = clock.now()
        val updated = if (row.second == null) {
            conn.prepareStatement(
                "UPDATE cloud_browser_sessions SET revoked_at = ? WHERE session_id_hash = ? AND revoked_at IS NULL",
            ).use { stmt ->
                stmt.setObject(1, now.toOffsetDateTime())
                stmt.setString(2, sessionIdHash)
                stmt.executeUpdate() > 0
            }
        } else false
        if (updated) {
            insertAdminAuditLogTx(
                tx = this,
                sourceIp = sourceIp,
                action = AdminAuditActions.BrowserSessionRevoke,
                targetType = AdminAuditTargetType.BrowserSession.dbValue(),
                targetId = sessionIdHash,
                outcome = AdminAuditOutcome.Succeeded.dbValue(),
                rawDetail = mapOf("sessionIdHash" to sessionIdHash, "userId" to row.first.value),
                now = now,
            )
        }
        AdminBrowserSessionRevokeResult(updated, sessionIdHash, row.first)
    }

    public suspend fun lookupAgentOwners(agentIds: Set<Int>): Map<Int, AdminAgentOwnership> {
        if (agentIds.isEmpty()) return emptyMap()
        return database.suspendTransaction {
            val conn = connection.connection as Connection
            conn.prepareStatement(
                "SELECT agent_id, tenant_id, owner_user_id FROM agents WHERE agent_id = ANY(?)",
            ).use { stmt ->
                stmt.setArray(1, conn.createArrayOf("int4", agentIds.toTypedArray()))
                stmt.executeQuery().use { rs ->
                    buildMap {
                        while (rs.next()) {
                            put(
                                rs.getInt("agent_id"),
                                AdminAgentOwnership(TenantId(rs.getString("tenant_id")), UserId(rs.getString("owner_user_id"))),
                            )
                        }
                    }
                }
            }
        }
    }

    private fun readStrictSingletonInvitationsEnabled(
        conn: Connection,
        quotedSchema: String,
    ): Boolean? = conn.createStatement().use { stmt ->
        // Full table scan without WHERE so false/null singleton or extra bad rows are never hidden.
        stmt.executeQuery("SELECT singleton, invitations_enabled FROM $quotedSchema.cloud_system_policy").use { rs ->
            if (!rs.next()) return null
            val singletonObj = rs.getObject(1)
            if (singletonObj == null || rs.wasNull() || singletonObj != true) return null
            val invitationsObj = rs.getObject(2)
            if (invitationsObj == null || rs.wasNull()) return null
            val invitationsEnabled = invitationsObj as? Boolean ?: return null
            if (rs.next()) return null
            invitationsEnabled
        }
    }

    private fun ResultSet.readNonNegativeLongOrNull(columnIndex: Int): Long? {
        val value = getObject(columnIndex)
        if (value == null || wasNull()) return null
        val number = value as? Long ?: return null
        return if (number >= 0L) number else null
    }

    /** Runs multi-statement admin reads in a transaction-local REPEATABLE READ, READ ONLY snapshot. */
    private suspend fun <T> readOnlySnapshot(block: JdbcTransaction.() -> T): T =
        database.physicalSuspendTransaction(
            isolation = PostgresTransactionIsolation.RepeatableReadReadOnly,
            block = block,
        )

    /**
     * Snapshot of the tenant's active owner retained from a locked roster scan.
     *
     * @property label Formatted owner label, or `null` when owner name columns were not requested.
     */
    private data class LockedActiveOwner(
        val id: UserId,
        val label: String?,
    )

    /**
     * Minimal state retained after locking all users in a tenant for an admin mutation.
     *
     * @property targetDeletingAt Target deletion timestamp, or `null` when the target is not marked for deletion.
     * @property activeOwner Active owner snapshot, or `null` when the tenant has no active owner;
     *   its [LockedActiveOwner.label] is `null` when owner name columns were not requested.
     */
    private data class LockedTenantUsers(
        val targetRole: TenantRole,
        val targetDeletingAt: Instant?,
        val activeOwner: LockedActiveOwner?,
    )

    private fun lockTenantRow(conn: Connection, tenantId: TenantId): Pair<TenantId, Instant?>? =
        conn.prepareStatement("SELECT tenant_id, deleting_at FROM tenants WHERE tenant_id = ? FOR UPDATE").use { stmt ->
            stmt.setString(1, tenantId.value)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) null else TenantId(rs.getString(1)) to rs.getInstantOrNull("deleting_at")
            }
        }

    private fun lockTenantUsers(
        conn: Connection,
        tenantId: TenantId,
        targetUserId: UserId,
        withOwnerLabel: Boolean,
    ): LockedTenantUsers {
        val columns = if (withOwnerLabel) {
            "user_id, tenant_role, deleting_at, username, display_name"
        } else {
            "user_id, tenant_role, deleting_at"
        }
        return conn.prepareStatement(
            "SELECT $columns FROM users WHERE tenant_id = ? ORDER BY user_id FOR UPDATE",
        ).use { stmt ->
            stmt.setString(1, tenantId.value)
            stmt.executeQuery().use { rs ->
                var targetRole: TenantRole? = null
                var targetDeletingAt: Instant? = null
                var activeOwner: LockedActiveOwner? = null
                while (rs.next()) {
                    val rowUserId = rs.getString(1)
                    val role = tenantRole(rs.getString(2))
                    val isTarget = rowUserId == targetUserId.value
                    val isOwner = role == TenantRole.Owner
                    if (!isTarget && !isOwner) continue
                    val deletingAt = rs.getInstantOrNull("deleting_at")
                    if (isTarget) {
                        targetRole = role
                        targetDeletingAt = deletingAt
                    }
                    if (isOwner && deletingAt == null) {
                        val label = if (withOwnerLabel) {
                            "${rs.getString("display_name")} (@${rs.getString("username")})"
                        } else {
                            null
                        }
                        activeOwner = LockedActiveOwner(UserId(rowUserId), label)
                    }
                }
                val resolvedTargetRole = targetRole
                    ?: throw AdminOperationException(AdminErrorCode.NotFound, "User not found.")
                LockedTenantUsers(
                    targetRole = resolvedTargetRole,
                    targetDeletingAt = targetDeletingAt,
                    activeOwner = activeOwner,
                )
            }
        }
    }

    private fun ResultSet.readTenantSummary(): AdminTenantSummary = AdminTenantSummary(
        tenantId = TenantId(getString("tenant_id")),
        name = getString("name"),
        createdAt = getInstant("created_at"),
        updatedAt = getInstant("updated_at"),
        deletingAt = getInstantOrNull("deleting_at"),
        activeMemberCount = getLong("active_members"),
        deletingMemberCount = getLong("deleting_members"),
        ownerUserId = getString("owner_user_id")?.let(::UserId),
        ownerUsername = getString("owner_username"),
        ownerDisplayName = getString("owner_display_name"),
    )

    private fun ResultSet.readUserSummary(): AdminUserSummary {
        val deletingAt = getInstantOrNull("deleting_at")
        return AdminUserSummary(
            userId = UserId(getString("user_id")),
            tenantId = TenantId(getString("tenant_id")),
            tenantName = getString("tenant_name"),
            username = getString("username"),
            displayName = getString("display_name"),
            role = tenantRole(getString("tenant_role")),
            status = if (deletingAt == null) AdminUserStatus.Active else AdminUserStatus.Deleting,
            deletingAt = deletingAt,
            createdAt = getInstant("created_at"),
            passwordUpdatedAt = getInstant("password_updated_at"),
        )
    }

    private fun ResultSet.readInvitationRecord(): AdminInvitationRecord = AdminInvitationRecord(
        inviteId = getString("invite_id"),
        tenantId = TenantId(getString("tenant_id")),
        role = tenantRole(getString("role")),
        invitedBy = getString("invited_by")?.let(::UserId),
        expiresAt = getInstant("expires_at"),
        acceptedAt = getInstantOrNull("accepted_at"),
        acceptedUserId = getString("accepted_user_id")?.let(::UserId),
        createdAt = getInstant("created_at"),
    )

    private fun Connection.insertAdminInvitation(
        tenantId: TenantId,
        inviteId: String,
        role: TenantRole,
        now: Instant,
        expiresInHours: Int,
        tokenHash: String,
    ): AdminInvitationRecord {
        val record = AdminInvitationRecord(
            inviteId = inviteId,
            tenantId = tenantId,
            role = role,
            expiresAt = now + expiresInHours.hours,
            createdAt = now,
        )
        prepareStatement(
            """INSERT INTO tenant_invitations (invite_id, tenant_id, role, token_hash, invited_by, expires_at, created_at)
               VALUES (?, ?, ?, ?, ?, ?, ?)""",
        ).use { stmt ->
            stmt.setString(1, record.inviteId)
            stmt.setString(2, record.tenantId.value)
            stmt.setString(3, record.role.name.lowercase())
            stmt.setString(4, tokenHash)
            stmt.setString(5, record.invitedBy?.value)
            stmt.setObject(6, record.expiresAt.toOffsetDateTime())
            stmt.setObject(7, record.createdAt.toOffsetDateTime())
            check(stmt.executeUpdate() == 1)
        }
        return record
    }

    private fun escapeLike(raw: String): String =
        raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
}

/** Post-commit cache invalidation for finalized tenant deletions across remote API replicas. */
public suspend fun broadcastTenantDeletionInvalidation(
    redis: SharedRedisClient,
    namespace: String,
    result: AdminTenantDeletionFinishResult,
    owners: RedisEnvironmentOwnerDirectory? = null,
) {
    if (result.hadMcpServers) {
        runCatching { publishMcpOAuthLiveChanged(redis, namespace) }
            .onFailure { adminStoreLogger.warn(credentialFailure("Publishing MCP tenant invalidation", it)) { "MCP invalidation hint failed." } }
    }
    if (result.hadEnvironments && owners != null) {
        runCatching { owners.signal(owners.changes) }
            .onFailure { adminStoreLogger.warn(credentialFailure("Publishing env tenant invalidation", it)) { "Environment invalidation hint failed." } }
    }
}
