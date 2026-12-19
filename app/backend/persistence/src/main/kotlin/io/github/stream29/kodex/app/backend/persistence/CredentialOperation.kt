package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.auth.PasskeyRejected
import io.github.stream29.kodex.backend.http.credentialFailure
import kotlinx.coroutines.CancellationException

/** PostgreSQL detail, parameters, deserialization messages and nested causes can quote credentials. */
public inline fun <T> credentialOperation(operation: String, action: () -> T): T = try {
    action()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (rejected: PasskeyRejected) {
    throw rejected
} catch (failure: PostgresFailure) {
    val state = failure.sqlState?.takeIf { it.matches(Regex("[0-9A-Z]{5}")) }
    val projected = credentialFailure("$operation: ${failure.kind}${state?.let { " SQLSTATE $it" }.orEmpty()}", failure)
    throw PostgresFailure(failure.kind, state, requireNotNull(projected.message), projected)
} catch (failure: Exception) {
    throw credentialFailure(operation, failure)
}
