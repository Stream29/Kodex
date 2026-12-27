package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.auth.AuthReason
import io.github.stream29.kodex.auth.AuthRejected
import io.github.stream29.kodex.auth.TenantInvitationService
import io.github.stream29.kodex.auth.TenantInvitationStore
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.rpc.models.CreateTenantInvitationRequest
import io.github.stream29.kodex.rpc.models.TenantInvitationInfo
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import java.sql.Connection
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.select

public fun cloudTenantInvitations(
    database: PostgresDatabase, redis: SharedRedisClient, namespace: String,
): TenantInvitationService = TenantInvitationService(
    PostgresTenantInvitationStore(database),
    RedisIpAttemptLimiter(redis, namespace, "invitation-lookup", 20, 1.minutes),
    RedisIpAttemptLimiter(redis, namespace, "invitation-accept", 10, 1.minutes),
    areInvitationsEnabled = { database.suspendTransaction { isInvitationsEnabled(lock = false) } },
)

public class PostgresTenantInvitationStore(private val database: PostgresDatabase) : TenantInvitationStore {
    private val fields = AuthInvitations.columns - AuthInvitations.tokenHash

    private fun invitation(row: ResultRow): TenantInvitationInfo = with(AuthInvitations) {
        TenantInvitationInfo(
            row[inviteId], TenantId(row[tenantId]), tenantRole(row[role]), row[invitedBy]?.let(::UserId),
            row[expiresAt], row[acceptedAt], row[acceptedUserId]?.let(::UserId), row[createdAt],
        )
    }

    override suspend fun list(caller: UserContext): List<TenantInvitationInfo> = database.suspendTransaction {
        lockTenant(caller.tenantId, forUpdate = false)
        lockCaller(caller, managerOnly = true)
        with(AuthInvitations) {
            select(fields).where { tenantId eq caller.tenantId.value }
                .orderBy(createdAt to SortOrder.DESC, inviteId to SortOrder.ASC).map(::invitation)
        }
    }

    override suspend fun revoke(caller: UserContext, inviteId: String): Boolean = database.suspendTransaction {
        lockTenant(caller.tenantId, forUpdate = false)
        lockCaller(caller, managerOnly = true)
        AuthInvitations.deleteWhere {
            (tenantId eq caller.tenantId.value) and (AuthInvitations.inviteId eq inviteId) and acceptedAt.isNull()
        } == 1
    }

    override suspend fun issue(
        caller: UserContext, request: CreateTenantInvitationRequest, hash: String,
    ): TenantInvitationInfo = database.suspendTransaction {
        lockTenant(caller.tenantId, forUpdate = false)
        lockCaller(caller, managerOnly = true)
        if (request.role == TenantRole.Owner) throw AuthRejected(AuthReason.FORBIDDEN)
        val now = Clock.System.now()
        val info = TenantInvitationInfo(
            UUID.randomUUID().toString(), caller.tenantId, request.role, caller.userId,
            now + request.expiresInHours.hours, null, null, now,
        )
        AuthInvitations.insert {
            it[inviteId] = info.inviteId
            it[tenantId] = caller.tenantId.value
            it[role] = request.role.name.lowercase()
            it[invitedBy] = caller.userId.value
            it[tokenHash] = hash
            it[expiresAt] = info.expiresAt
            it[createdAt] = now
        }
        info
    }

    private fun JdbcTransaction.pending(hash: String, lock: Boolean): TenantInvitationInfo? = with(AuthInvitations) {
        if (!isInvitationsEnabled(lock = lock)) return null
        val query = select(fields).where { (tokenHash eq hash) and acceptedAt.isNull() and (expiresAt greater Clock.System.now()) }
        val info = (if (lock) query.forUpdate() else query).singleOrNull()?.let(::invitation) ?: return null
        if (!isTenantActive(info.tenantId.value, lock = false)) return null
        info
    }

    override suspend fun pending(hash: String): TenantInvitationInfo? = database.suspendTransaction { pending(hash, false) }

    override suspend fun accept(
        hash: String, userId: UserId, displayName: String, passwordHash: String,
    ): UserContext? = database.suspendTransaction {
        val peek = with(AuthInvitations) {
            select(tenantId, role).where { (tokenHash eq hash) and acceptedAt.isNull() and (expiresAt greater Clock.System.now()) }
                .singleOrNull()
        } ?: return@suspendTransaction null
        val targetTenantId = peek[AuthInvitations.tenantId]
        val targetRole = peek[AuthInvitations.role]
        // Lock policy then tenants before re-reading the invitation so owner invitations serialize with transfers, deletes, and policy toggles.
        if (!isInvitationsEnabled(lock = true)) throw AuthRejected(AuthReason.INVALID_INVITATION)
        lockTenant(TenantId(targetTenantId), forUpdate = targetRole == "owner")
        val invitation = pending(hash, true) ?: return@suspendTransaction null
        if (invitation.tenantId.value != targetTenantId || invitation.role.name.lowercase() != targetRole) {
            return@suspendTransaction null
        }
        val jdbc = connection.connection as Connection
        if (invitation.role == TenantRole.Owner) {
            val hasActiveOwner = jdbc.prepareStatement(
                "SELECT 1 FROM users WHERE tenant_id = ? AND tenant_role = 'owner' AND deleting_at IS NULL LIMIT 1",
            ).use { stmt ->
                stmt.setString(1, invitation.tenantId.value)
                stmt.executeQuery().use { it.next() }
            }
            if (hasActiveOwner) throw AuthRejected(AuthReason.INVALID_INVITATION)
        }
        val now = Clock.System.now()
        val inserted = AuthUsers.insertIgnore {
            it[AuthUsers.userId] = userId.value
            it[tenantId] = invitation.tenantId.value
            it[AuthUsers.displayName] = displayName
            it[role] = invitation.role.name.lowercase()
            it[AuthUsers.passwordHash] = passwordHash
            it[passwordUpdatedAt] = now
            it[createdAt] = now
        }.insertedCount
        if (inserted != 1) return@suspendTransaction null
        // A concurrent user-id claim may have blocked the insert past expiry. Roll the user back too.
        jdbc.prepareStatement(
            """UPDATE tenant_invitations SET accepted_at = statement_timestamp(), accepted_user_id = ?
               WHERE invite_id = ? AND accepted_at IS NULL AND expires_at > statement_timestamp()""",
        ).use { stmt ->
            stmt.setString(1, userId.value)
            stmt.setString(2, invitation.inviteId)
            if (stmt.executeUpdate() != 1) throw AuthRejected(AuthReason.INVALID_INVITATION)
        }
        UserContext(userId, invitation.tenantId, invitation.role)
    }
}
