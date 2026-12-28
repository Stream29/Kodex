package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.auth.AcceptedTenantInvitation
import io.github.stream29.kodex.auth.AuthReason
import io.github.stream29.kodex.auth.AuthRejected
import io.github.stream29.kodex.auth.AuthTransaction
import io.github.stream29.kodex.auth.EmailChallengeIssueOutcome
import io.github.stream29.kodex.auth.EmailChallengeMatch
import io.github.stream29.kodex.auth.EmailChallengeScope
import io.github.stream29.kodex.auth.EmailPurpose
import io.github.stream29.kodex.auth.PreparedEmailChallenge
import io.github.stream29.kodex.auth.StoredEmailChallenge
import io.github.stream29.kodex.auth.EmailVerificationService
import io.github.stream29.kodex.auth.TenantInvitationService
import io.github.stream29.kodex.auth.TenantInvitationStore
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.rpc.models.CreateTenantInvitationRequest
import io.github.stream29.kodex.rpc.models.LoginIdentity
import io.github.stream29.kodex.rpc.models.TenantInvitationInfo
import io.github.stream29.kodex.rpc.models.TenantInvitationPreview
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
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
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

    private fun JdbcTransaction.pendingRecord(hash: String, lock: Boolean): TenantInvitationInfo? = with(AuthInvitations) {
        val now = CustomFunction<Instant>("statement_timestamp", expiresAt.columnType)
        val query = select(fields).where {
            (tokenHash eq hash) and acceptedAt.isNull() and (expiresAt greater now)
        }
        val row = (if (lock) query.forUpdate() else query).singleOrNull() ?: return null
        if (lock) {
            val stillValid = (connection.connection as Connection).prepareStatement(
                "SELECT 1 FROM tenant_invitations WHERE invite_id = ? AND accepted_at IS NULL AND expires_at > clock_timestamp()",
            ).use { stmt ->
                stmt.setString(1, row[inviteId])
                stmt.executeQuery().use { it.next() }
            }
            if (!stillValid) return null
        }
        invitation(row)
    }

    override suspend fun pending(hash: String): TenantInvitationPreview? = database.suspendTransaction {
        if (!isInvitationsEnabled(lock = false)) return@suspendTransaction null
        val now = CustomFunction<Instant>("statement_timestamp", AuthInvitations.expiresAt.columnType)
        AuthInvitations.innerJoin(AuthTenants, { AuthInvitations.tenantId }, { AuthTenants.tenantId })
            .select(AuthTenants.name, AuthInvitations.role, AuthInvitations.expiresAt)
            .where {
                (AuthInvitations.tokenHash eq hash) and
                    AuthInvitations.acceptedAt.isNull() and
                    (AuthInvitations.expiresAt greater now) and
                    AuthTenants.deletingAt.isNull()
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
        displayName: String,
        passwordHash: String,
        issue: AuthTransaction.() -> T,
    ): AcceptedTenantInvitation<T> = database.suspendTransaction {
        val (targetTenantId, targetRole) = peekInvitation(hash)
            ?: throw AuthRejected(AuthReason.INVALID_INVITATION)
        // Lock policy then tenants before locking the invitation so owner invitations serialize with transfers, deletes, and policy toggles.
        if (!isInvitationsEnabled(lock = true)) throw AuthRejected(AuthReason.INVALID_INVITATION)
        lockTenant(targetTenantId, forUpdate = targetRole == TenantRole.Owner)
        val invitation = pendingRecord(hash, lock = true)
            ?: throw AuthRejected(AuthReason.INVALID_INVITATION)
        if (invitation.tenantId != targetTenantId || invitation.role != targetRole) {
            throw AuthRejected(AuthReason.INVALID_INVITATION)
        }
        if (invitation.role == TenantRole.Owner && hasActiveOwner(invitation.tenantId)) {
            throw AuthRejected(AuthReason.INVALID_INVITATION)
        }
        val userId = insertUser(
            tenantId = invitation.tenantId,
            username = username,
            email = null,
            displayName = displayName,
            passwordHash = passwordHash,
            role = invitation.role,
        )
        // A concurrent lock wait may have crossed expiry. Roll back the inserted user too.
        if (!consumeInvitation(invitation.inviteId, userId)) throw AuthRejected(AuthReason.INVALID_INVITATION)
        val user = UserContext(userId, invitation.tenantId, invitation.role)
        val issued = checkNotNull(issue(PostgresAuthTransaction(this, user))) {
            "Invitation acceptance issuer returned null."
        }
        AcceptedTenantInvitation(user, issued)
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
            val invitation = pendingRecord(tokenHash, lock = true)
                ?: return@suspendTransaction EmailChallengeIssueOutcome.SubjectRejected
            if (invitation.tenantId != targetTenantId || invitation.role != targetRole) {
                return@suspendTransaction EmailChallengeIssueOutcome.SubjectRejected
            }
            val scope = EmailChallengeScope(EmailPurpose.Invite, invitation.inviteId, invitation.tenantId)
            when (val outcome = issueEmailCode(scope, emailDigest, invitation.expiresAt, prepare)) {
                is EmailChallengeIssueOutcome.Issued -> outcome
                EmailChallengeIssueOutcome.RateLimited -> throw EmailRateLimited()
                EmailChallengeIssueOutcome.SubjectRejected -> throw InvitationIssueSubjectRejected()
            }
        }
    } catch (_: EmailRateLimited) {
        EmailChallengeIssueOutcome.RateLimited
    } catch (_: InvitationIssueSubjectRejected) {
        EmailChallengeIssueOutcome.SubjectRejected
    }

    override suspend fun <T : Any> acceptWithEmail(
        hash: String,
        username: LoginIdentity.Username,
        email: LoginIdentity.Email,
        displayName: String,
        passwordHash: String,
        verify: (EmailChallengeScope, StoredEmailChallenge) -> EmailChallengeMatch,
        issue: AuthTransaction.() -> T,
    ): AcceptedTenantInvitation<T>? = try {
        database.suspendTransaction {
            val (targetTenantId, targetRole) = peekInvitation(hash) ?: return@suspendTransaction null
            // Lock policy then tenants before locking the invitation so owner invitations serialize with transfers, deletes, and policy toggles.
            if (!isInvitationsEnabled(lock = true)) return@suspendTransaction null
            if (!lockActiveTenant(targetTenantId, forUpdate = targetRole == TenantRole.Owner)) {
                return@suspendTransaction null
            }
            val invitation = pendingRecord(hash, lock = true) ?: return@suspendTransaction null
            if (invitation.tenantId != targetTenantId || invitation.role != targetRole) {
                return@suspendTransaction null
            }
            if (invitation.role == TenantRole.Owner && hasActiveOwner(invitation.tenantId)) {
                return@suspendTransaction null
            }
            val scope = EmailChallengeScope(EmailPurpose.Invite, invitation.inviteId, invitation.tenantId)
            // On WrongCode or TargetMismatch, consumeEmailCode returns null after any decrement so this commit persists it.
            val challengeExpiresAt = consumeEmailCode(scope, verify) ?: return@suspendTransaction null
            val userId = insertUser(
                tenantId = invitation.tenantId,
                username = username,
                email = email,
                displayName = displayName,
                passwordHash = passwordHash,
                role = invitation.role,
            )
            val verified = (connection.connection as Connection).prepareStatement(
                "UPDATE users SET email_verified_at = clock_timestamp() WHERE user_id = ? AND email = ?",
            ).use { stmt ->
                stmt.setString(1, userId.value)
                stmt.setString(2, email.value)
                stmt.executeUpdate()
            }
            if (verified != 1) throw InvitationAcceptRejected()
            // Recheck both invitation and challenge expiry with PG real-time clock after potentially blocking unique-key writes.
            if (!consumeInvitation(invitation.inviteId, userId, challengeExpiresAt)) throw InvitationAcceptRejected()
            val user = UserContext(userId, invitation.tenantId, invitation.role)
            val issued = checkNotNull(issue(PostgresAuthTransaction(this, user))) {
                "Invitation acceptance issuer returned null."
            }
            AcceptedTenantInvitation(user, issued)
        }
    } catch (_: InvitationAcceptRejected) {
        null
    } catch (failure: AuthRejected) {
        if (failure.reason == AuthReason.LOGIN_IDENTITY_UNAVAILABLE) null else throw failure
    }
}

private class InvitationAcceptRejected : RuntimeException()
private class InvitationIssueSubjectRejected : RuntimeException()

private fun Instant.toOffsetDateTime(): OffsetDateTime = toJavaInstant().atOffset(ZoneOffset.UTC)
