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

/** Thrown when the caller's `turnId` no longer owns the active Turn (missing or evicted). */
public class TurnInvalidException(
    message: String = "Turn is invalid or evicted",
    cause: Throwable? = null,
) : TurnStoreException(message, cause)

/** Thrown when an atomic operation observes that the Turn is cancelling. */
public class TurnCancellingException(
    message: String = "Turn is cancelling",
    cause: Throwable? = null,
) : TurnStoreException(message, cause)

/** Thrown by [TurnStore.finishTurn] with `force = false` when queued control commands remain. */
public class TurnHasPendingControlsException(
    message: String = "Pending control commands remain in queue",
    cause: Throwable? = null,
) : TurnStoreException(message, cause)
