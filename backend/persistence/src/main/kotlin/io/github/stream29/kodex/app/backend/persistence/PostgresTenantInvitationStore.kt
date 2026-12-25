package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.auth.AuthReason
import io.github.stream29.kodex.auth.AuthRejected
import io.github.stream29.kodex.auth.TenantInvitationService
import io.github.stream29.kodex.auth.TenantInvitationStore
import io.github.stream29.kodex.identity.TenantId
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
        lockCaller(caller, ownerOnly = true)
        with(AuthInvitations) {
            select(fields).where { tenantId eq caller.tenantId.value }
                .orderBy(createdAt to SortOrder.DESC, inviteId to SortOrder.ASC).map(::invitation)
        }
    }

    override suspend fun revoke(caller: UserContext, inviteId: String): Boolean = database.suspendTransaction {
        lockCaller(caller, ownerOnly = true)
        AuthInvitations.deleteWhere {
            (tenantId eq caller.tenantId.value) and (AuthInvitations.inviteId eq inviteId) and acceptedAt.isNull()
        } == 1
    }

    override suspend fun issue(
        caller: UserContext, request: CreateTenantInvitationRequest, hash: String,
    ): TenantInvitationInfo = database.suspendTransaction {
        lockCaller(caller, ownerOnly = true)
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

    private fun pending(hash: String, lock: Boolean): TenantInvitationInfo? = with(AuthInvitations) {
        val query = select(fields).where { (tokenHash eq hash) and acceptedAt.isNull() and (expiresAt greater Clock.System.now()) }
        (if (lock) query.forUpdate() else query).singleOrNull()?.let(::invitation)
    }

    override suspend fun pending(hash: String): TenantInvitationInfo? = database.suspendTransaction { pending(hash, false) }

    override suspend fun accept(
        hash: String, userId: UserId, displayName: String, passwordHash: String,
    ): UserContext? = database.suspendTransaction {
        val invitation = pending(hash, true) ?: return@suspendTransaction null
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
        (connection.connection as Connection).prepareStatement(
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
