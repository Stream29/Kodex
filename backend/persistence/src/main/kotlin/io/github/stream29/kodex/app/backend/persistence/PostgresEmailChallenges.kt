package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.auth.EmailChallengeIssueOutcome
import io.github.stream29.kodex.auth.EmailChallengeMatch
import io.github.stream29.kodex.auth.EmailChallengeScope
import io.github.stream29.kodex.auth.EmailPurpose
import io.github.stream29.kodex.auth.EmailSendLimitDimension
import io.github.stream29.kodex.auth.EmailVerificationPolicy
import io.github.stream29.kodex.auth.PreparedEmailChallenge
import io.github.stream29.kodex.auth.StoredEmailChallenge
import io.github.stream29.kodex.auth.emailSendLimitKeyDigest
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Types
import java.time.OffsetDateTime
import java.time.ZoneOffset
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource
import kotlin.time.toJavaInstant
import kotlin.time.toKotlinInstant
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction

/** Thrown inside an issuing transaction so the caller rolls back both send-limit rows and returns RateLimited. */
internal class EmailRateLimited : RuntimeException()

/** Thrown inside an invitation issuing transaction so the caller rolls back and returns SubjectRejected. */
internal class InvitationIssueSubjectRejected : RuntimeException()

private class SendLimitKey(
    val dimension: EmailSendLimitDimension,
    val keyDigest: ByteArray,
)

private class LockedSendLimit(
    val key: SendLimitKey,
    val windowStart: Instant,
    val sendCount: Int,
    val lastSentAt: Instant,
    val inserted: Boolean,
)

private class NextSendLimit(
    val key: SendLimitKey,
    val windowStart: Instant,
    val sendCount: Int,
)

private fun Instant.toOffsetDateTime(): OffsetDateTime = toJavaInstant().atOffset(ZoneOffset.UTC)

private fun ResultSet.getKotlinInstant(column: Int): Instant =
    getObject(column, OffsetDateTime::class.java).toInstant().toKotlinInstant()

internal fun queryClockTimestamp(conn: Connection): Instant =
    conn.createStatement().use { stmt ->
        stmt.executeQuery("SELECT clock_timestamp()").use { rows ->
            check(rows.next()) { "SELECT clock_timestamp() returned no row." }
            rows.getKotlinInstant(1)
        }
    }

private fun EmailPurpose.subjectColumn(): String = when (this) {
    EmailPurpose.Invite -> "invite_id"
    EmailPurpose.Account -> "user_id"
}

private fun EmailPurpose.otherSubjectColumn(): String = when (this) {
    EmailPurpose.Invite -> "user_id"
    EmailPurpose.Account -> "invite_id"
}

private fun EmailPurpose.subjectLimitDimension(): EmailSendLimitDimension = when (this) {
    EmailPurpose.Invite -> EmailSendLimitDimension.Invite
    EmailPurpose.Account -> EmailSendLimitDimension.User
}

/**
 * Issues or replaces the challenge row for [scope] inside the caller's transaction after the caller has
 * locked the policy/tenant and subject row (`tenant_invitations` or `users`).
 *
 * Acquires both `email_send_limits` rows in PK order `(dimension, key_digest)` (`email` before `invite`/`user`)
 * via `INSERT ... ON CONFLICT DO UPDATE ... RETURNING`, locks any existing challenge row, then evaluates
 * expiry, 60-second cross-window cooldown, and 5-per-hour window against a single post-lock `clock_timestamp()`.
 *
 * Both [EmailRateLimited] and [InvitationIssueSubjectRejected] must escape the enclosing top-level
 * transaction so the caller rolls back the entire transaction (including any inserted send-limit rows)
 * and maps them outside the transaction boundary.
 *
 * @throws EmailRateLimited when either bucket violates cooldown or window quota.
 * @throws InvitationIssueSubjectRejected when an invitation expires before or while waiting for locks.
 */
internal fun JdbcTransaction.issueEmailCode(
    scope: EmailChallengeScope,
    emailDigest: ByteArray,
    invitationExpiresAt: Instant?,
    prepare: (EmailChallengeScope, Instant) -> PreparedEmailChallenge,
): EmailChallengeIssueOutcome.Issued {
    require(emailDigest.size == EmailVerificationPolicy.TargetDigestBytes) {
        "emailDigest must be ${EmailVerificationPolicy.TargetDigestBytes} bytes."
    }
    require(scope.subjectId.isNotEmpty()) { "Challenge subjectId must not be empty." }
    when (scope.purpose) {
        EmailPurpose.Invite -> require(invitationExpiresAt != null) {
            "invitationExpiresAt is required for Invite challenges."
        }
        EmailPurpose.Account -> require(invitationExpiresAt == null) {
            "invitationExpiresAt must be null for Account challenges."
        }
    }

    val conn = connection.connection as Connection
    if (invitationExpiresAt != null && invitationExpiresAt <= queryClockTimestamp(conn)) {
        throw InvitationIssueSubjectRejected()
    }

    val emailKey = SendLimitKey(EmailSendLimitDimension.Email, emailDigest)
    val subjectDimension = scope.purpose.subjectLimitDimension()
    val subjectKey = SendLimitKey(subjectDimension, emailSendLimitKeyDigest(subjectDimension, scope.subjectId))

    // PK order (dimension, key_digest): "email" < "invite" < "user".
    val emailLimit = lockOrCreateSendLimit(conn, emailKey)
    val subjectLimit = lockOrCreateSendLimit(conn, subjectKey)
    val challengeExists = lockExistingChallenge(conn, scope)

    val now = queryClockTimestamp(conn)
    val issueMark = TimeSource.Monotonic.markNow()
    if (invitationExpiresAt != null && invitationExpiresAt <= now) {
        throw InvitationIssueSubjectRejected()
    }

    val nextEmailLimit = evaluateSendLimit(emailLimit, now)
    val nextSubjectLimit = evaluateSendLimit(subjectLimit, now)

    val defaultExpiresAt = now + EmailVerificationPolicy.ChallengeTtlSeconds.seconds
    val expiresAt = if (invitationExpiresAt != null && invitationExpiresAt < defaultExpiresAt) {
        invitationExpiresAt
    } else {
        defaultExpiresAt
    }

    val prepared = prepare(scope, expiresAt)
    require(prepared.expiresAt == expiresAt) { "Prepared challenge expiresAt must match the issued expiry." }

    updateSendLimits(conn, nextEmailLimit, nextSubjectLimit, now)
    replaceChallenge(conn, scope, challengeExists, prepared)

    return EmailChallengeIssueOutcome.Issued(
        expiresAt = expiresAt,
        issueMark = issueMark,
    )
}

/**
 * Locks and verifies the active challenge for [scope] inside the caller's transaction after the caller has
 * locked the subject row (`tenant_invitations` or `users`).
 *
 * Returns the challenge's `expires_at` only on [EmailChallengeMatch.Matched] (after deleting the challenge row),
 * leaving callers to run the potentially blocking unique-key write and re-check expiry against `clock_timestamp()`.
 * On [EmailChallengeMatch.WrongCode], decrements `attempts_left` (or deletes at `1`) and returns `null` normally
 * so the caller's transaction commits the attempt deduction.
 */
internal fun JdbcTransaction.consumeEmailCode(
    scope: EmailChallengeScope,
    verify: (EmailChallengeScope, StoredEmailChallenge) -> EmailChallengeMatch,
): Instant? {
    require(scope.subjectId.isNotEmpty()) { "Challenge subjectId must not be empty." }
    val conn = connection.connection as Connection
    val subjectCol = scope.purpose.subjectColumn()
    val otherCol = scope.purpose.otherSubjectColumn()

    val stored = conn.prepareStatement(
        """SELECT target_digest, generation_salt, code_mac, expires_at, attempts_left
           FROM email_challenges
           WHERE $subjectCol = ? AND $otherCol IS NULL
           FOR UPDATE""",
    ).use { stmt ->
        stmt.setString(1, scope.subjectId)
        stmt.executeQuery().use { rows ->
            if (!rows.next()) return null
            val targetDigest = rows.getBytes(1)
            val generationSalt = rows.getBytes(2)
            val codeMac = rows.getBytes(3)
            val expiresAt = rows.getKotlinInstant(4)
            val attemptsLeft = rows.getInt(5)
            if (attemptsLeft !in 1..EmailVerificationPolicy.MaxAttempts) return null
            StoredEmailChallenge(
                targetDigest = targetDigest,
                generationSalt = generationSalt,
                codeMac = codeMac,
                expiresAt = expiresAt,
                attemptsLeft = attemptsLeft,
            )
        }
    }
    // Keep clock_timestamp() in a separate query so it runs strictly after FOR UPDATE completes.
    if (stored.expiresAt <= queryClockTimestamp(conn)) return null

    return when (verify(scope, stored)) {
        EmailChallengeMatch.TargetMismatch -> null
        EmailChallengeMatch.WrongCode -> {
            if (stored.attemptsLeft == 1) {
                deleteChallenge(conn, scope)
            } else {
                decrementChallengeAttempts(conn, scope, stored.attemptsLeft)
            }
            null
        }
        EmailChallengeMatch.Matched -> {
            deleteChallenge(conn, scope)
            stored.expiresAt
        }
    }
}

private fun lockOrCreateSendLimit(conn: Connection, key: SendLimitKey): LockedSendLimit =
    conn.prepareStatement(
        """INSERT INTO email_send_limits (dimension, key_digest, window_start, send_count, last_sent_at)
           VALUES (?, ?, clock_timestamp(), 1, clock_timestamp())
           ON CONFLICT (dimension, key_digest) DO UPDATE
               SET send_count = email_send_limits.send_count
           RETURNING window_start, send_count, last_sent_at, (xmax = 0) AS inserted""",
    ).use { stmt ->
        stmt.setString(1, key.dimension.wireName)
        stmt.setBytes(2, key.keyDigest)
        stmt.executeQuery().use { rows ->
            check(rows.next()) { "Upserting email_send_limits did not return a row." }
            LockedSendLimit(
                key = key,
                windowStart = rows.getKotlinInstant(1),
                sendCount = rows.getInt(2),
                lastSentAt = rows.getKotlinInstant(3),
                inserted = rows.getBoolean(4),
            )
        }
    }

private fun evaluateSendLimit(current: LockedSendLimit, now: Instant): NextSendLimit {
    if (current.inserted) {
        return NextSendLimit(key = current.key, windowStart = now, sendCount = 1)
    }
    if (now < current.lastSentAt + EmailVerificationPolicy.CooldownSeconds.seconds) {
        throw EmailRateLimited()
    }
    if (now >= current.windowStart + EmailVerificationPolicy.SendWindowSeconds.seconds) {
        return NextSendLimit(key = current.key, windowStart = now, sendCount = 1)
    }
    if (current.sendCount >= EmailVerificationPolicy.MaxSendsPerWindow) {
        throw EmailRateLimited()
    }
    return NextSendLimit(key = current.key, windowStart = current.windowStart, sendCount = current.sendCount + 1)
}

private fun updateSendLimits(
    conn: Connection,
    emailLimit: NextSendLimit,
    subjectLimit: NextSendLimit,
    now: Instant,
) {
    conn.prepareStatement(
        """UPDATE email_send_limits AS l
           SET window_start = v.ws, send_count = v.n, last_sent_at = ?::timestamptz
           FROM (VALUES (?::text, ?::bytea, ?::timestamptz, ?::integer),
                        (?::text, ?::bytea, ?::timestamptz, ?::integer)) AS v(dim, digest, ws, n)
           WHERE l.dimension = v.dim AND l.key_digest = v.digest""",
    ).use { stmt ->
        stmt.setObject(1, now.toOffsetDateTime())
        fun bindLimit(startIndex: Int, next: NextSendLimit) {
            stmt.setString(startIndex, next.key.dimension.wireName)
            stmt.setBytes(startIndex + 1, next.key.keyDigest)
            stmt.setObject(startIndex + 2, next.windowStart.toOffsetDateTime())
            stmt.setInt(startIndex + 3, next.sendCount)
        }
        bindLimit(2, emailLimit)
        bindLimit(6, subjectLimit)
        check(stmt.executeUpdate() == 2) { "Updating locked email_send_limits rows affected unexpected row count." }
    }
}

private fun lockExistingChallenge(conn: Connection, scope: EmailChallengeScope): Boolean {
    val subjectCol = scope.purpose.subjectColumn()
    val otherCol = scope.purpose.otherSubjectColumn()
    return conn.prepareStatement(
        "SELECT 1 FROM email_challenges WHERE $subjectCol = ? AND $otherCol IS NULL FOR UPDATE",
    ).use { stmt ->
        stmt.setString(1, scope.subjectId)
        stmt.executeQuery().use { it.next() }
    }
}

private fun replaceChallenge(
    conn: Connection,
    scope: EmailChallengeScope,
    exists: Boolean,
    prepared: PreparedEmailChallenge,
) {
    if (exists) {
        val subjectCol = scope.purpose.subjectColumn()
        val otherCol = scope.purpose.otherSubjectColumn()
        conn.prepareStatement(
            """UPDATE email_challenges
               SET target_digest = ?, generation_salt = ?, code_mac = ?, expires_at = ?, attempts_left = ?
               WHERE $subjectCol = ? AND $otherCol IS NULL""",
        ).use { stmt ->
            stmt.setBytes(1, prepared.targetDigest)
            stmt.setBytes(2, prepared.generationSalt)
            stmt.setBytes(3, prepared.codeMac)
            stmt.setObject(4, prepared.expiresAt.toOffsetDateTime())
            stmt.setInt(5, prepared.attemptsLeft)
            stmt.setString(6, scope.subjectId)
            check(stmt.executeUpdate() == 1) { "Updating locked email_challenges row affected unexpected row count." }
        }
    } else {
        conn.prepareStatement(
            """INSERT INTO email_challenges (
                   invite_id, user_id, target_digest, generation_salt, code_mac, expires_at, attempts_left
               ) VALUES (?, ?, ?, ?, ?, ?, ?)""",
        ).use { stmt ->
            when (scope.purpose) {
                EmailPurpose.Invite -> {
                    stmt.setString(1, scope.subjectId)
                    stmt.setNull(2, Types.VARCHAR)
                }
                EmailPurpose.Account -> {
                    stmt.setNull(1, Types.VARCHAR)
                    stmt.setString(2, scope.subjectId)
                }
            }
            stmt.setBytes(3, prepared.targetDigest)
            stmt.setBytes(4, prepared.generationSalt)
            stmt.setBytes(5, prepared.codeMac)
            stmt.setObject(6, prepared.expiresAt.toOffsetDateTime())
            stmt.setInt(7, prepared.attemptsLeft)
            check(stmt.executeUpdate() == 1) { "Inserting email_challenges row affected unexpected row count." }
        }
    }
}

private fun decrementChallengeAttempts(conn: Connection, scope: EmailChallengeScope, expectedAttemptsLeft: Int) {
    val subjectCol = scope.purpose.subjectColumn()
    val otherCol = scope.purpose.otherSubjectColumn()
    conn.prepareStatement(
        """UPDATE email_challenges
           SET attempts_left = attempts_left - 1
           WHERE $subjectCol = ? AND $otherCol IS NULL AND attempts_left = ?""",
    ).use { stmt ->
        stmt.setString(1, scope.subjectId)
        stmt.setInt(2, expectedAttemptsLeft)
        check(stmt.executeUpdate() == 1) { "Decrementing email_challenges attempts affected unexpected row count." }
    }
}

private fun deleteChallenge(conn: Connection, scope: EmailChallengeScope) {
    val subjectCol = scope.purpose.subjectColumn()
    val otherCol = scope.purpose.otherSubjectColumn()
    conn.prepareStatement(
        "DELETE FROM email_challenges WHERE $subjectCol = ? AND $otherCol IS NULL",
    ).use { stmt ->
        stmt.setString(1, scope.subjectId)
        check(stmt.executeUpdate() == 1) { "Deleting locked email_challenges row affected unexpected row count." }
    }
}
