package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.auth.AcceptedTenantInvitation
import io.github.stream29.kodex.auth.AuthReason
import io.github.stream29.kodex.auth.AuthRejected
import io.github.stream29.kodex.auth.AuthTransaction
import io.github.stream29.kodex.auth.EmailChallengeIssueOutcome
import io.github.stream29.kodex.auth.EmailChallengeScope
import io.github.stream29.kodex.auth.EmailPurpose
import io.github.stream29.kodex.auth.PreparedEmailChallenge
import io.github.stream29.kodex.auth.EmailVerificationService
import io.github.stream29.kodex.auth.InvitationEmailCheck
import io.github.stream29.kodex.auth.TenantInvitationService
import io.github.stream29.kodex.auth.TenantInvitationStore
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.rpc.models.CreateTenantInvitationRequest
import io.github.stream29.kodex.rpc.models.LoginIdentity
import io.github.stream29.kodex.rpc.models.TenantInvitationInfo
import io.github.stream29.kodex.rpc.models.TenantInvitationPageSize
import io.github.stream29.kodex.rpc.models.TenantInvitationPreview
import io.github.stream29.kodex.rpc.models.TenantInvitationQuery
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import java.sql.Connection
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlin.time.toJavaInstant
import org.jetbrains.exposed.v1.core.CustomFunction
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.innerJoin
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.notExists
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select

public fun cloudTenantInvitations(
    database: PostgresDatabase,
    redis: SharedRedisClient,
    namespace: String,
    emailVerification: EmailVerificationService,
): TenantInvitationService = TenantInvitationService(
    PostgresTenantInvitationStore(database),
    RedisIpAttemptLimiter(redis, namespace, "invitation-lookup", 20, 1.minutes),
    RedisIpAttemptLimiter(redis, namespace, "invitation-accept", 10, 1.minutes),
    emailVerification = emailVerification,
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

    override suspend fun list(
        caller: UserContext,
        query: TenantInvitationQuery,
    ): List<TenantInvitationInfo> = database.suspendTransaction {
        lockTenant(caller.tenantId, forUpdate = false)
        lockCaller(caller, managerOnly = true)
        with(AuthInvitations) {
            val page = select(fields).where { tenantId eq caller.tenantId.value }
            if (query.unacceptedOnly) page.andWhere { acceptedAt.isNull() }
            query.after?.let { cursor ->
                page.andWhere {
                    (createdAt less cursor.createdAt) or
                        ((createdAt eq cursor.createdAt) and (inviteId greater cursor.inviteId))
                }
            }
            page.orderBy(createdAt to SortOrder.DESC, inviteId to SortOrder.ASC)
                .limit(TenantInvitationPageSize)
                .map(::invitation)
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

    private fun JdbcTransaction.peekInvitation(hash: String): Pair<TenantId, TenantRole>? = with(AuthInvitations) {
        val now = CustomFunction<Instant>("statement_timestamp", expiresAt.columnType)
        select(tenantId, role).where {
            (tokenHash eq hash) and acceptedAt.isNull() and (expiresAt greater now)
        }.singleOrNull()?.let { TenantId(it[tenantId]) to tenantRole(it[role]) }
    }

    private fun JdbcTransaction.lockActiveTenant(tenantId: TenantId, forUpdate: Boolean): Boolean {
        val mode = if (forUpdate) "FOR UPDATE" else "FOR SHARE"
        return (connection.connection as Connection).prepareStatement(
            "SELECT 1 FROM tenants WHERE tenant_id = ? AND deleting_at IS NULL $mode",
        ).use { stmt ->
            stmt.setString(1, tenantId.value)
            stmt.executeQuery().use { it.next() }
        }
    }

    private fun JdbcTransaction.hasActiveOwner(tenantId: TenantId): Boolean =
        (connection.connection as Connection).prepareStatement(
            "SELECT 1 FROM users WHERE tenant_id = ? AND tenant_role = 'owner' AND deleting_at IS NULL LIMIT 1",
        ).use { stmt ->
            stmt.setString(1, tenantId.value)
            stmt.executeQuery().use { it.next() }
        }

    private fun JdbcTransaction.consumeInvitation(
        inviteId: String,
        userId: UserId,
        challengeExpiresAt: Instant? = null,
    ): Boolean {
        val sql = if (challengeExpiresAt == null) {
            """UPDATE tenant_invitations SET accepted_at = clock_timestamp(), accepted_user_id = ?
               WHERE invite_id = ? AND accepted_at IS NULL AND expires_at > clock_timestamp()"""
        } else {
            """UPDATE tenant_invitations SET accepted_at = clock_timestamp(), accepted_user_id = ?
               WHERE invite_id = ? AND accepted_at IS NULL
                 AND expires_at > clock_timestamp()
                 AND CAST(? AS timestamptz) > clock_timestamp()"""
        }
        return (connection.connection as Connection).prepareStatement(sql).use { stmt ->
            stmt.setString(1, userId.value)
            stmt.setString(2, inviteId)
            if (challengeExpiresAt != null) stmt.setObject(3, challengeExpiresAt.toOffsetDateTime())
            stmt.executeUpdate() == 1
        }
    }

    private class LockedInvitation(
        val inviteId: String,
        val tenantId: TenantId,
        val role: TenantRole,
        val expiresAt: Instant,
    )

    /**
     * @return the locked pending invitation projection, or `null` if no row matches or post-lock revalidation fails.
     */
    private fun JdbcTransaction.pendingRecord(hash: String): LockedInvitation? = with(AuthInvitations) {
        val now = CustomFunction<Instant>("statement_timestamp", expiresAt.columnType)
        val row = select(inviteId, tenantId, role, expiresAt).where {
            (tokenHash eq hash) and acceptedAt.isNull() and (expiresAt greater now)
        }.forUpdate().singleOrNull() ?: return null
        val stillValid = (connection.connection as Connection).prepareStatement(
            "SELECT 1 FROM tenant_invitations WHERE invite_id = ? AND accepted_at IS NULL AND expires_at > clock_timestamp()",
        ).use { stmt ->
            stmt.setString(1, row[inviteId])
            stmt.executeQuery().use { it.next() }
        }
        if (!stillValid) return null
        LockedInvitation(row[inviteId], TenantId(row[tenantId]), tenantRole(row[role]), row[expiresAt])
    }

    override suspend fun pending(hash: String, forPreview: Boolean): TenantInvitationPreview? = database.suspendTransaction {
        if (!isInvitationsEnabled(lock = false)) return@suspendTransaction null
        val now = CustomFunction<Instant>("statement_timestamp", AuthInvitations.expiresAt.columnType)
        AuthInvitations.innerJoin(AuthTenants, { AuthInvitations.tenantId }, { AuthTenants.tenantId })
            .select(AuthTenants.name, AuthInvitations.role, AuthInvitations.expiresAt)
            .where {
                val base = (AuthInvitations.tokenHash eq hash) and
                    AuthInvitations.acceptedAt.isNull() and
                    (AuthInvitations.expiresAt greater now) and
                    AuthTenants.deletingAt.isNull()
                if (!forPreview) {
                    base
                } else {
                    val activeOwner = AuthUsers.select(AuthUsers.userId).where {
                        (AuthUsers.tenantId eq AuthInvitations.tenantId) and
                            (AuthUsers.role eq "owner") and
                            AuthUsers.isActive()
                    }
                    base and ((AuthInvitations.role neq "owner") or notExists(activeOwner))
                }
            }
            .singleOrNull()
            ?.let {
                TenantInvitationPreview(
                    tenantName = it[AuthTenants.name],
                    role = tenantRole(it[AuthInvitations.role]),
                    expiresAt = it[AuthInvitations.expiresAt],
                )
            }
    }

    override suspend fun <T : Any> accept(
        hash: String,
        username: LoginIdentity.Username,
        emailCheck: InvitationEmailCheck?,
        displayName: String,
        passwordHash: String,
        issue: AuthTransaction.() -> T,
    ): AcceptedTenantInvitation<T>? {
        fun reject(reason: AuthReason): AcceptedTenantInvitation<T>? =
            if (emailCheck == null) throw AuthRejected(reason) else null

        return try {
            database.suspendTransaction {
                val (targetTenantId, targetRole) = peekInvitation(hash)
                    ?: return@suspendTransaction reject(AuthReason.INVALID_INVITATION)
                // Lock policy then tenants before locking the invitation so owner invitations serialize with transfers, deletes, and policy toggles.
                if (!isInvitationsEnabled(lock = true)) {
                    return@suspendTransaction reject(AuthReason.INVALID_INVITATION)
                }
                if (!lockActiveTenant(targetTenantId, forUpdate = targetRole == TenantRole.Owner)) {
                    return@suspendTransaction reject(AuthReason.FORBIDDEN)
                }
                val invitation = pendingRecord(hash)
                    ?: return@suspendTransaction reject(AuthReason.INVALID_INVITATION)
                if (invitation.tenantId != targetTenantId || invitation.role != targetRole) {
                    return@suspendTransaction reject(AuthReason.INVALID_INVITATION)
                }
                if (invitation.role == TenantRole.Owner && hasActiveOwner(invitation.tenantId)) {
                    return@suspendTransaction reject(AuthReason.INVALID_INVITATION)
                }
                val challengeExpiresAt = if (emailCheck == null) {
                    null
                } else {
                    val scope = EmailChallengeScope(EmailPurpose.Invite, invitation.inviteId, invitation.tenantId)
                    // On WrongCode or TargetMismatch, consumeEmailCode returns null after any decrement so this commit persists it.
                    consumeEmailCode(scope, emailCheck::verify) ?: return@suspendTransaction null
                }
                val userId = insertUser(
                    tenantId = invitation.tenantId,
                    username = username,
                    email = emailCheck?.email,
                    displayName = displayName,
                    passwordHash = passwordHash,
                    role = invitation.role,
                )
                if (emailCheck != null) {
                    val verified = (connection.connection as Connection).prepareStatement(
                        "UPDATE users SET email_verified_at = clock_timestamp() WHERE user_id = ? AND email = ?",
                    ).use { stmt ->
                        stmt.setString(1, userId.value)
                        stmt.setString(2, emailCheck.email.value)
                        stmt.executeUpdate()
                    }
                    if (verified != 1) throw InvitationAcceptRejected()
                }
                // Recheck invitation expiry (and challenge expiry when emailCheck != null) with PG real-time clock after potentially blocking unique-key writes.
                if (!consumeInvitation(invitation.inviteId, userId, challengeExpiresAt)) {
                    throw InvitationAcceptRejected()
                }
                val user = UserContext(userId, invitation.tenantId, invitation.role)
                val issued = checkNotNull(issue(PostgresAuthTransaction(this, user))) {
                    "Invitation acceptance issuer returned null."
                }
                AcceptedTenantInvitation(user, issued)
            }
        } catch (_: InvitationAcceptRejected) {
            reject(AuthReason.INVALID_INVITATION)
        } catch (failure: AuthRejected) {
            if (emailCheck != null && failure.reason == AuthReason.LOGIN_IDENTITY_UNAVAILABLE) null else throw failure
        }
    }

    override suspend fun issueEmailChallenge(
        tokenHash: String,
        emailDigest: ByteArray,
        prepare: (EmailChallengeScope, Instant) -> PreparedEmailChallenge,
    ): EmailChallengeIssueOutcome = try {
        database.suspendTransaction {
            val (targetTenantId, targetRole) = peekInvitation(tokenHash)
                ?: return@suspendTransaction EmailChallengeIssueOutcome.SubjectRejected
            // Lock policy then tenant before locking the invitation so serialization matches accept.
            if (!isInvitationsEnabled(lock = true)) return@suspendTransaction EmailChallengeIssueOutcome.SubjectRejected
            if (!lockActiveTenant(targetTenantId, forUpdate = false)) {
                return@suspendTransaction EmailChallengeIssueOutcome.SubjectRejected
            }
            val invitation = pendingRecord(tokenHash)
                ?: return@suspendTransaction EmailChallengeIssueOutcome.SubjectRejected
            if (invitation.tenantId != targetTenantId || invitation.role != targetRole) {
                return@suspendTransaction EmailChallengeIssueOutcome.SubjectRejected
            }
            if (invitation.role == TenantRole.Owner && hasActiveOwner(invitation.tenantId)) {
                return@suspendTransaction EmailChallengeIssueOutcome.SubjectRejected
            }
            val scope = EmailChallengeScope(EmailPurpose.Invite, invitation.inviteId, invitation.tenantId)
            issueEmailCode(scope, emailDigest, invitation.expiresAt, prepare)
        }
    } catch (_: EmailRateLimited) {
        EmailChallengeIssueOutcome.RateLimited
    } catch (_: InvitationIssueSubjectRejected) {
        EmailChallengeIssueOutcome.SubjectRejected
    }
}

private class InvitationAcceptRejected : RuntimeException()

private fun Instant.toOffsetDateTime(): OffsetDateTime = toJavaInstant().atOffset(ZoneOffset.UTC)
