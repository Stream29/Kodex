package io.github.stream29.kodex.agentstate.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellationReason

/** Optional host capability for providers whose pending questions lose their waiter on interruption. */
public interface AskUserWaiterCleanup {
    public suspend fun cancelPendingAskUsers(reason: AskUserCancellationReason)

    /**
     * Checks whether this host still owns its original execution lease (even while `Cancelling`).
     * Used by ACP explicit Stop (A34) so a worker that already lost its lease never sends a
     * belated wire cancellation.
     */
    public suspend fun stillOwnsLease(): Boolean = true
}
