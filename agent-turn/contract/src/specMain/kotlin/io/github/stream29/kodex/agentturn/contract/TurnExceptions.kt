package io.github.stream29.kodex.agentturn.contract

/**
 * Base semantic exception thrown by [TurnStore] atomic operations.
 */
public open class TurnStoreException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/** Thrown by [TurnStore.startTurn] when an active Turn already owns the Agent slot. */
public class TurnAlreadyActiveException(
    message: String = "Active turn already exists",
    cause: Throwable? = null,
) : TurnStoreException(message, cause)

/**
 * Thrown by [TurnStore.startTurn] when no live lease owns the Agent slot, but an expired
 * lease or active Watchdog recovery claim has not yet handed off recovery.
 */
public class TurnRecoveryPendingException(
    message: String = "Expired turn recovery is still pending Watchdog handoff",
    cause: Throwable? = null,
) : TurnStoreException(message, cause)

/** Thrown when the caller's lease no longer owns the active Turn (missing or evicted). */
public class TurnInvalidException(
    message: String = "Turn is invalid or evicted",
    cause: Throwable? = null,
) : TurnStoreException(message, cause)

/** Thrown when an atomic operation observes that the Turn is cancelling. */
public class TurnCancellingException(
    message: String = "Turn is cancelling",
    cause: Throwable? = null,
) : TurnStoreException(message, cause)
