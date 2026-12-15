package io.github.stream29.kodex.rpc.server

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.backend.http.BusinessErrorCode

internal val AgentEffectsLogger = KotlinLogging.logger("AgentEffects")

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
public class AgentAskDisabled(message: String) : IllegalStateException(message)
public class AgentProviderUnavailable(message: String) : IllegalStateException(message)
public class AgentProviderFailed(message: String) : IllegalStateException(message)
public class AgentImageInputUnsupported(message: String) : IllegalArgumentException(message)

/** At least one pending call was completed and committed before a later completion failed. */
public class AgentPendingClearPartiallyCommitted(cause: Exception) : IllegalStateException(cause.message, cause)
