package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.auth.PasskeyRejected
import io.github.stream29.kodex.backend.http.credentialFailure
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import kotlinx.coroutines.CancellationException

/** PostgreSQL detail, parameters, deserialization messages and nested causes can quote credentials. */
public inline fun <T> credentialOperation(operation: String, action: () -> T): T = try {
    action()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (handoff: StorageHandoff) {
    throw handoff
} catch (rejected: PasskeyRejected) {
    throw rejected
} catch (failure: PostgresFailure) {
    throw failure.redactCredentials(operation)
} catch (failure: Exception) {
    throw credentialFailure(operation, failure)
}

@PublishedApi
internal fun PostgresFailure.redactCredentials(operation: String): PostgresFailure {
    val state = sqlState?.takeIf { it.matches(Regex("[0-9A-Z]{5}")) }
    val projected = credentialFailure("$operation: $kind${state?.let { " SQLSTATE $it" }.orEmpty()}", this)
    return PostgresFailure(kind, state, requireNotNull(projected.message), projected)
}
