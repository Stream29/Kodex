package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import kotlinx.coroutines.CancellationException
import org.jetbrains.exposed.v1.exceptions.ExposedSQLException
import org.postgresql.util.PSQLException
import java.io.EOFException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.sql.BatchUpdateException
import java.sql.SQLException
import java.sql.SQLRecoverableException
import java.sql.SQLTimeoutException
import java.sql.SQLTransientConnectionException
import java.util.Collections
import java.util.IdentityHashMap
import javax.net.ssl.SSLException

/** PostgreSQL custom SQLSTATE emitted by `expand.sql` / `switch.sql` fences for outdated application versions. */
public const val StorageHandoffSqlState: String = "KD426"

private fun newIdentityVisitedSet(): MutableSet<Throwable> =
    Collections.newSetFromMap(IdentityHashMap())

private fun isLostReplyOrConnectionError(error: Throwable): Boolean =
    error is SSLException ||
        error is ConnectException ||
        error is UnknownHostException ||
        error is SocketException ||
        error is SocketTimeoutException ||
        error is EOFException ||
        error is SQLTransientConnectionException ||
        error is SQLTimeoutException ||
        error is SQLRecoverableException

/**
 * Primary-pool-only version fence matcher.
 *
 * Performs a deterministic, identity-cycle-free depth-first traversal over both `cause` and
 * `SQLException.nextException` edges (including Exposed and batch wrappers) without dropping
 * secondary edges and without inspecting `suppressed` or message text. Wrapper `cause` has
 * priority over `nextException` except on `BatchUpdateException`, where `nextException` (the
 * ordered first batch statement error) precedes `cause`. Any preceding real SQL error,
 * lost-reply/connection error, [PostgresFailure], or cancellation terminates matching with
 * `false`; only a first substantive `PSQLException` with `serverErrorMessage.sqlState == "KD426"`
 * matches.
 */
public fun isPrimaryStorageHandoff(error: Throwable): Boolean {
    if (error is StorageHandoff) return true
    val visited = newIdentityVisitedSet()
    val pending = ArrayDeque<Throwable>()
    pending.addLast(error)

    fun pushOrdered(first: Throwable?, second: Throwable?) {
        if (second != null) pending.addLast(second)
        if (first != null) pending.addLast(first)
    }

    while (pending.isNotEmpty()) {
        val current = pending.removeLast()
        if (!visited.add(current)) continue
        when {
            current is StorageHandoff -> return true
            current is CancellationException -> return false
            current is PostgresFailure -> return false
            isLostReplyOrConnectionError(current) -> return false
            current is PSQLException -> {
                val serverState = current.serverErrorMessage?.sqlState
                if (serverState != null) {
                    return serverState == StorageHandoffSqlState
                }
                if (!current.sqlState.isNullOrEmpty()) return false
                pushOrdered(first = current.cause, second = current.nextException)
            }
            current is ExposedSQLException -> {
                val state = current.sqlState
                if (!state.isNullOrEmpty() && state != StorageHandoffSqlState) return false
                pushOrdered(first = current.cause, second = current.nextException)
            }
            current is BatchUpdateException -> {
                val state = current.sqlState
                if (!state.isNullOrEmpty() && state != StorageHandoffSqlState) return false
                pushOrdered(first = current.nextException, second = current.cause)
            }
            current is SQLException -> {
                val state = current.sqlState
                if (!state.isNullOrEmpty() && state != StorageHandoffSqlState) return false
                pushOrdered(first = current.cause, second = current.nextException)
            }
            else -> current.cause?.let(pending::addLast)
        }
    }
    return false
}

/** Maps a PostgreSQL 5-character `SQLSTATE` code to [PostgresErrorKind]. */
public fun classifyPostgresSqlState(sqlState: String?): PostgresErrorKind = when {
    sqlState == null -> PostgresErrorKind.Other
    sqlState == "23505" -> PostgresErrorKind.UniqueViolation
    sqlState == "23503" -> PostgresErrorKind.ForeignKeyViolation
    sqlState == "23514" -> PostgresErrorKind.CheckViolation
    sqlState == "23502" -> PostgresErrorKind.NotNullViolation
    sqlState == "57014" -> PostgresErrorKind.QueryCanceled
    sqlState == "55P03" -> PostgresErrorKind.LockNotAvailable
    sqlState == "40001" -> PostgresErrorKind.SerializationFailure
    sqlState == "40P01" -> PostgresErrorKind.DeadlockDetected
    sqlState == "42501" -> PostgresErrorKind.InsufficientPrivilege
    sqlState == "25006" -> PostgresErrorKind.ReadOnlySqlTransaction
    sqlState.startsWith("08") -> PostgresErrorKind.ConnectionException
    sqlState.startsWith("22") -> PostgresErrorKind.DataException
    sqlState.startsWith("42") -> PostgresErrorKind.SyntaxOrAccessError
    else -> PostgresErrorKind.Other
}

internal fun redactSecrets(raw: String?, secrets: Collection<String>): String {
    var result = raw.orEmpty()
    for (secret in secrets) {
        if (secret.isNotEmpty() && secret in result) {
            result = result.replace(secret, "<redacted>")
        }
    }
    return result
}

internal fun findSqlException(error: Throwable): SQLException? {
    var current: Throwable? = error
    var fallback: SQLException? = null
    val visited = newIdentityVisitedSet()
    while (current != null && visited.add(current)) {
        if (current is PSQLException) return current
        if (current is SQLException) {
            if (fallback == null) fallback = current
            var next = current.nextException
            while (next != null && visited.add(next)) {
                if (next is PSQLException) return next
                next = next.nextException
            }
        }
        current = current.cause
    }
    return fallback
}

internal fun hasConnectionCause(error: Throwable): Boolean {
    var current: Throwable? = error
    val visited = newIdentityVisitedSet()
    while (current != null && visited.add(current)) {
        if (current is SSLException ||
            current is ConnectException ||
            current is UnknownHostException ||
            current is SocketException ||
            current is SQLTransientConnectionException
        ) {
            return true
        }
        current = current.cause
    }
    return false
}

internal fun mapPostgresException(
    error: Throwable,
    secrets: Collection<String> = emptyList(),
): PostgresFailure {
    if (error is PostgresFailure) return error
    val sqlEx = findSqlException(error)
    val sqlState = sqlEx?.sqlState
    val classified = classifyPostgresSqlState(sqlState)
    val kind = if (classified == PostgresErrorKind.Other && hasConnectionCause(error)) {
        PostgresErrorKind.ConnectionException
    } else {
        classified
    }
    val rawMessage = sqlEx?.message ?: error.message ?: "PostgreSQL operation failed"
    val safeMessage = redactSecrets(rawMessage, secrets)
    val prefix = if (sqlState != null) "PostgreSQL error [$kind/$sqlState]: " else "PostgreSQL error [$kind]: "
    return PostgresFailure(kind = kind, sqlState = sqlState, message = prefix + safeMessage, cause = error)
}
