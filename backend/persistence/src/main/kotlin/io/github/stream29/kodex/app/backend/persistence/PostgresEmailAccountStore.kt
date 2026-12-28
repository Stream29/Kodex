package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.auth.AccountEmailState
import io.github.stream29.kodex.auth.EmailAccountStore
import io.github.stream29.kodex.auth.EmailChallengeIssueOutcome
import io.github.stream29.kodex.auth.EmailChallengeMatch
import io.github.stream29.kodex.auth.EmailChallengeScope
import io.github.stream29.kodex.auth.EmailPurpose
import io.github.stream29.kodex.auth.EmailVerificationPolicy
import io.github.stream29.kodex.auth.PreparedEmailChallenge
import io.github.stream29.kodex.auth.StoredEmailChallenge
import io.github.stream29.kodex.auth.UserPasswordRecord
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.rpc.models.LoginIdentity
import java.sql.Connection
import java.sql.SQLException
import kotlin.time.Instant
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.innerJoin
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.select
import org.postgresql.util.PSQLException

private class ConfirmAccountRejected : RuntimeException()

public class PostgresEmailAccountStore(
    private val database: PostgresDatabase,
) : EmailAccountStore {
    override suspend fun accountEmail(caller: UserContext): AccountEmailState? = database.suspendTransaction {
        AuthUsers.innerJoin(AuthTenants, { AuthUsers.tenantId }, { AuthTenants.tenantId })
            .select(AuthUsers.email, AuthUsers.emailVerifiedAt)
            .where {
                (AuthUsers.userId eq caller.userId.value) and
                    (AuthUsers.tenantId eq caller.tenantId.value) and
                    (AuthUsers.role eq caller.role.name.lowercase()) and
                    AuthUsers.isActive() and
                    AuthTenants.deletingAt.isNull()
            }
            .singleOrNull()
            ?.let { AccountEmailState(email = it[AuthUsers.email], verifiedAt = it[AuthUsers.emailVerifiedAt]) }
    }

    override suspend fun issueAccountEmailChallenge(
        expected: UserPasswordRecord,
        emailDigest: ByteArray,
        prepare: (EmailChallengeScope, Instant) -> PreparedEmailChallenge,
    ): EmailChallengeIssueOutcome {
        require(emailDigest.size == EmailVerificationPolicy.TargetDigestBytes) {
            "emailDigest must be ${EmailVerificationPolicy.TargetDigestBytes} bytes."
        }
        return try {
            database.suspendTransaction {
                if (!lockActiveAccountSnapshot(expected)) {
                    return@suspendTransaction EmailChallengeIssueOutcome.SubjectRejected
                }
                val scope = EmailChallengeScope(
                    purpose = EmailPurpose.Account,
                    subjectId = expected.user.userId.value,
                    tenantId = expected.user.tenantId,
                )
                issueEmailCode(
                    scope = scope,
                    emailDigest = emailDigest,
                    invitationExpiresAt = null,
                    prepare = prepare,
                )
            }
        } catch (_: EmailRateLimited) {
            EmailChallengeIssueOutcome.RateLimited
        }
    }

    override suspend fun confirmAccountEmail(
        expected: UserPasswordRecord,
        email: LoginIdentity.Email,
        verify: (EmailChallengeScope, StoredEmailChallenge) -> EmailChallengeMatch,
    ): Boolean = try {
        database.suspendTransaction {
            if (!lockActiveAccountSnapshot(expected)) return@suspendTransaction false
            val scope = EmailChallengeScope(
                purpose = EmailPurpose.Account,
                subjectId = expected.user.userId.value,
                tenantId = expected.user.tenantId,
            )
            val challengeExpiresAt = consumeEmailCode(scope, verify) ?: return@suspendTransaction false
            val conn = connection.connection as Connection
            val updated = conn.prepareStatement(
                """UPDATE users
                   SET email = ?, email_verified_at = clock_timestamp()
                   WHERE user_id = ?
                     AND tenant_id = ?
                     AND tenant_role = ?
                     AND deleting_at IS NULL
                     AND password_hash = ?""",
            ).use { stmt ->
                stmt.setString(1, email.value)
                stmt.setString(2, expected.user.userId.value)
                stmt.setString(3, expected.user.tenantId.value)
                stmt.setString(4, expected.user.role.name.lowercase())
                stmt.setString(5, expected.passwordHash)
                stmt.executeUpdate()
            }
            if (updated != 1) throw ConfirmAccountRejected()
            // Re-check after the potentially blocking unique-index write on users_email_key.
            if (challengeExpiresAt <= queryClockTimestamp(conn)) throw ConfirmAccountRejected()
            true
        }
    } catch (_: ConfirmAccountRejected) {
        false
    } catch (failure: PostgresFailure) {
        if (isEmailUniqueConflict(failure)) false else throw failure
    }
}

private fun JdbcTransaction.lockActiveAccountSnapshot(expected: UserPasswordRecord): Boolean {
    val conn = connection.connection as Connection
    val tenantActive = conn.prepareStatement(
        "SELECT 1 FROM tenants WHERE tenant_id = ? AND deleting_at IS NULL FOR SHARE",
    ).use { stmt ->
        stmt.setString(1, expected.user.tenantId.value)
        stmt.executeQuery().use { it.next() }
    }
    if (!tenantActive) return false
    return conn.prepareStatement(
        """SELECT 1 FROM users
           WHERE user_id = ? AND tenant_id = ? AND tenant_role = ? AND deleting_at IS NULL AND password_hash = ?
           FOR UPDATE""",
    ).use { stmt ->
        stmt.setString(1, expected.user.userId.value)
        stmt.setString(2, expected.user.tenantId.value)
        stmt.setString(3, expected.user.role.name.lowercase())
        stmt.setString(4, expected.passwordHash)
        stmt.executeQuery().use { it.next() }
    }
}

private fun isEmailUniqueConflict(failure: Throwable): Boolean {
    val visited = HashSet<Throwable>()
    var current: Throwable? = failure
    while (current != null && visited.add(current)) {
        if (current is PSQLException && current.isEmailUniqueViolation()) return true
        if (current is SQLException) {
            var next = current.nextException
            while (next != null && visited.add(next)) {
                if (next is PSQLException && next.isEmailUniqueViolation()) return true
                next = next.nextException
            }
        }
        current = current.cause
    }
    return false
}

private fun PSQLException.isEmailUniqueViolation(): Boolean {
    if (sqlState != "23505") return false
    val server = serverErrorMessage ?: return false
    return server.table == "users" && server.constraint == "users_email_key"
}
