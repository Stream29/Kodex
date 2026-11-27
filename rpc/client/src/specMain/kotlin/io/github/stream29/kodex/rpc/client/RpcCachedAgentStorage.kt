package io.github.stream29.kodex.rpc.client

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.ObservableKodexAgentStorage
import io.github.stream29.kodex.rpc.contract.AgentRuntimeRpc
import kotlinx.coroutines.CoroutineScope

/**
 * Opens one frontend storage binding in this owner's lifetime.
 *
 * [rpc] must come from the restoring client. The Agent must already be active.
 * Only existing exact entries are cached; metadata is initialized once and then observed.
 * Cancelling the owner releases this binding, not the shared client or backend Session.
 * Metadata failure invalidates the binding and follows the owner's exception policy.
 * There is no activation, resubscription, query retry or frontend-generated nonce.
 */
public expect suspend fun CoroutineScope.rpcCachedAgentStorage(
    agentId: AgentId,
    rpc: AgentRuntimeRpc,
): ObservableKodexAgentStorage
