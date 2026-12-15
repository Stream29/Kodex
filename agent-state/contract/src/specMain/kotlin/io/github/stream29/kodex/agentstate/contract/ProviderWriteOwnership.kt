package io.github.stream29.kodex.agentstate.contract

import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TurnBarrierMismatchException
import kotlinx.coroutines.CancellationException

/** A transient infrastructure interruption to be recovered without a terminal turn outcome. */
public open class RecoverableTurnInterruptionException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/** Whether execution ended without a terminal error to write on the current timeline. */
public fun Throwable.isProviderWriteOwnershipLost(): Boolean =
    this is CancellationException || this is RecoverableTurnInterruptionException ||
        this is RevertClockMismatchException ||
        this is TurnBarrierMismatchException ||
        (this is MainTrackFrontierMismatchException && actual.turnClock != expectedTurnClock)
