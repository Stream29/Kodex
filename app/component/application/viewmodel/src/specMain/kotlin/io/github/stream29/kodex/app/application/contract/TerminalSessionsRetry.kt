package io.github.stream29.kodex.app.application.contract

import io.github.stream29.kodex.app.agent.contract.AgentTerminalsLoadState

/** Optional retry capability on the exact terminal list observation, not on a selected Agent ID. */
public interface TerminalSessionsRetry {
    public fun retry(failure: AgentTerminalsLoadState.Failed)
}
