package io.github.stream29.kodex.agentstate.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellationReason

/** Optional host capability for providers whose pending questions lose their waiter on interruption. */
public interface AskUserWaiterCleanup {
    public suspend fun cancelPendingAskUsers(reason: AskUserCancellationReason)
}
