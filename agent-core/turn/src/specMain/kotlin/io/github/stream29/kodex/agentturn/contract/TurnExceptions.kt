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

/**
 * Thrown when an authoritative physical existence check confirms the target Agent has been
 * deleted (for example, a missing `controls_ver` on an empty queue whose Agent row is gone).
 * Callers must map this to `AgentNotFound` rather than fabricating version `0` or an empty EOF.
 */
public class TurnAgentDeletedException(
    message: String = "Agent has been deleted",
    cause: Throwable? = null,
) : TurnStoreException(message, cause)

/**
 * Thrown only when the store proves this attempt performed no business write and rejected the
 * request deterministically (such as missing version on a non-empty queue, non-canonical or
 * corrupted version, or a version that cannot be incremented past `Long.MAX_VALUE`).
 * Callers must map this to `UNAVAILABLE` / `NotApplied` without downgrading unknown transport errors.
 */
public class TurnNotAdmittedException(
    message: String = "Turn control operation was not admitted",
    cause: Throwable? = null,
) : TurnStoreException(message, cause)

/**
 * Thrown by [TurnStore.startTurn] or [TurnStore.acquireParkedStopLease] when the store confirms
 * that pre-verified start eligibility was invalidated before lease acquisition.
 */
public class TurnStartInvalidatedException(
    message: String = "Turn start eligibility was invalidated before lease acquisition",
    cause: Throwable? = null,
) : TurnStoreException(message, cause)
