package io.github.stream29.kodex.agentstorage.postgres

import org.postgresql.util.PSQLException
import java.net.ConnectException
import java.net.SocketException
import java.net.UnknownHostException
import java.sql.SQLException
import java.sql.SQLTransientConnectionException
import javax.net.ssl.SSLException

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
    val visited = HashSet<Throwable>()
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
    val visited = HashSet<Throwable>()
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
