package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.auth.EmailVerificationPolicy
import io.github.stream29.kodex.identity.UserId
import java.sql.Connection
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction

internal const val EmailCleanupBatchSize: Int = 500
internal const val EmailCleanupMaxBatchesPerTick: Int = 100

/** Clears any user-bound verification challenge in the caller's transaction without touching send limits. */
internal fun JdbcTransaction.deleteEmailChallengesForUser(userId: UserId): Int =
    (connection.connection as Connection).prepareStatement(
        "DELETE FROM email_challenges WHERE user_id = ?",
    ).use { stmt ->
        stmt.setString(1, userId.value)
        stmt.executeUpdate()
    }

/** Clears all user-bound verification challenges for the given users without touching send limits. */
internal fun JdbcTransaction.deleteEmailChallengesForUsers(userIds: Collection<UserId>): Int {
    if (userIds.isEmpty()) return 0
    val conn = connection.connection as Connection
    return conn.prepareStatement(
        "DELETE FROM email_challenges WHERE user_id = ANY(?)",
    ).use { stmt ->
        stmt.setArray(1, conn.createArrayOf("text", userIds.map { it.value }.toTypedArray()))
        stmt.executeUpdate()
    }
}

/**
 * Deletes one bounded batch of expired challenges.
 * Uses `statement_timestamp()` (STABLE) for the `expires_at` index scan, locks candidates with
 * `FOR UPDATE SKIP LOCKED`, and re-checks expiry against `clock_timestamp()` after locking.
 */
internal fun JdbcTransaction.deleteExpiredEmailChallengesBatch(batchSize: Int = EmailCleanupBatchSize): Int {
    require(batchSize > 0) { "batchSize must be positive: $batchSize" }
    return (connection.connection as Connection).prepareStatement(
        """WITH picked AS MATERIALIZED (
               SELECT ctid AS row_ctid
               FROM email_challenges
               WHERE expires_at <= statement_timestamp()
               ORDER BY expires_at ASC
               LIMIT ?
               FOR UPDATE SKIP LOCKED
           )
           DELETE FROM email_challenges e
           USING picked p
           WHERE e.ctid = p.row_ctid
             AND e.expires_at <= clock_timestamp()""",
    ).use { stmt ->
        stmt.setInt(1, batchSize)
        stmt.executeUpdate()
    }
}

/**
 * Deletes one bounded batch of send-limit buckets whose [EmailVerificationPolicy.SendWindowSeconds]
 * window and [EmailVerificationPolicy.CooldownSeconds] cooldown have both ended. Uses
 * `statement_timestamp()` (STABLE) for the `window_start` index scan, locks candidates with
 * `FOR UPDATE SKIP LOCKED`, and re-checks both bounds against `clock_timestamp()`.
 */
internal fun JdbcTransaction.deleteExpiredEmailSendLimitsBatch(batchSize: Int = EmailCleanupBatchSize): Int {
    require(batchSize > 0) { "batchSize must be positive: $batchSize" }
    fun expiredAt(clock: String): String =
        "l.window_start <= $clock - make_interval(secs => ?) AND l.last_sent_at <= $clock - make_interval(secs => ?)"
    return (connection.connection as Connection).prepareStatement(
        """WITH picked AS MATERIALIZED (
               SELECT dimension, key_digest
               FROM email_send_limits l
               WHERE ${expiredAt("statement_timestamp()")}
               ORDER BY window_start ASC
               LIMIT ?
               FOR UPDATE SKIP LOCKED
           )
           DELETE FROM email_send_limits l
           USING picked p
           WHERE l.dimension = p.dimension
             AND l.key_digest = p.key_digest
             AND ${expiredAt("clock_timestamp()")}""",
    ).use { stmt ->
        fun bindBounds(startIndex: Int) {
            stmt.setLong(startIndex, EmailVerificationPolicy.SendWindowSeconds)
            stmt.setInt(startIndex + 1, EmailVerificationPolicy.CooldownSeconds)
        }
        bindBounds(1)
        stmt.setInt(3, batchSize)
        bindBounds(4)
        stmt.executeUpdate()
    }
}

internal suspend fun cleanupEmailVerificationBatches(
    database: PostgresDatabase,
    batchSize: Int = EmailCleanupBatchSize,
    maxBatches: Int = EmailCleanupMaxBatchesPerTick,
    deleteBatch: JdbcTransaction.(Int) -> Int,
) {
    require(batchSize > 0) { "batchSize must be positive: $batchSize" }
    require(maxBatches > 0) { "maxBatches must be positive: $maxBatches" }
    repeat(maxBatches) {
        if (!currentCoroutineContext().isActive) return
        val deleted = database.suspendTransaction { deleteBatch(batchSize) }
        if (deleted < batchSize) return
    }
}
