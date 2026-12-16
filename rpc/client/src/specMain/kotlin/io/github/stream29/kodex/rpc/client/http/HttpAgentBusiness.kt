package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.rpc.contract.http.AgentBusiness

/** Non-owning domain adapter. Tie waits/collections to the current view Job; non-replayable
 * commands never become reads or accept a replacement target when the receipt is lost. */
public expect fun httpAgentBusiness(client: BusinessHttpClient): AgentBusiness
