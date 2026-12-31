package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.models.AuthSession

/**
 * Non-owning domain adapter without a bound subject. Snapshot (A67), history (A68) and
 * contextSources (A73) require the session overload. Tie waits/collections to the current view
 * Job; non-replayable commands never become reads or accept a replacement target when the receipt
 * is lost.
 */
public expect fun httpAgentBusiness(client: BusinessHttpClient): AgentBusiness

/**
 * Non-owning domain adapter pinning snapshot (A67), history (A68) and contextSources (A73) calls
 * to the validated session's backend, user and tenant. Tie waits/collections to the current view
 * Job; non-replayable commands never become reads or accept a replacement target when the receipt
 * is lost.
 */
public expect fun httpAgentBusiness(client: BusinessHttpClient, session: AuthSession): AgentBusiness
