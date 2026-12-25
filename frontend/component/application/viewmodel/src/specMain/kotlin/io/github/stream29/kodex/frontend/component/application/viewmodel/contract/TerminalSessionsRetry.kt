package io.github.stream29.kodex.frontend.component.application.viewmodel.contract

import io.github.stream29.kodex.frontend.component.agent.contract.AgentTerminalsLoadState

/** Optional retry capability on the exact terminal list observation, not on a selected Agent ID. */
public interface TerminalSessionsRetry {
    public fun retry(failure: AgentTerminalsLoadState.Failed)
}
