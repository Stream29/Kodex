package io.github.stream29.kodex.agentsession

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

internal val AgentEffectsLogger = KotlinLogging.logger("AgentEffects")

/** The backend lifetime no longer admits work. The gate alone cannot describe a caller's earlier effects. */
public class BackendStopping private constructor(
    public val operationNotStarted: Boolean,
    cause: BackendStopping?,
) : IllegalStateException("Backend is stopping.", cause) {
    public constructor() : this(false, null)

    public fun beforeOperation(): BackendStopping = BackendStopping(true, this)
}

/** Domain rejection to translate at the business HTTP boundary; no write was admitted. */
public class AgentOperationRejected(
    public val code: BusinessErrorCode,
    message: String,
) : IllegalArgumentException(message)

internal suspend inline fun <T> mapRevertMismatch(
    code: BusinessErrorCode = BusinessErrorCode.REVERT_CLOCK_MISMATCH,
    block: () -> T,
): T = try {
    block()
} catch (failure: RevertClockMismatchException) {
    throw AgentOperationRejected(code, checkNotNull(failure.message)).apply { initCause(failure) }
}

/** A rejection from the actual runtime admission boundary, not from an HTTP preflight. */
public class AgentTurnBusy(message: String) : IllegalStateException(message)
public class AgentHistoryBoundaryInvalid(message: String) : IllegalArgumentException(message)
public class AgentWorkingDirectoryInvalid(message: String) : IllegalArgumentException(message)
public class AgentProviderUnavailable(message: String) : IllegalStateException(message)

/** At least one pending call was completed and committed before a later completion failed. */
public class AgentPendingClearPartiallyCommitted(cause: Exception) : IllegalStateException(cause.message, cause)

/** Release every acquired resource without replacing the operation's primary failure. */
public suspend fun closeBackendResources(
    primary: Throwable?,
    vararg releases: suspend () -> Unit,
) {
    var failure = primary
    withContext(NonCancellable) {
        for (release in releases) {
            try {
                release()
            } catch (cleanup: Throwable) {
                if (failure == null) failure = cleanup
                else if (failure !== cleanup) failure.addSuppressed(cleanup)
            }
        }
    }
    if (primary == null) failure?.let { throw it }
}
